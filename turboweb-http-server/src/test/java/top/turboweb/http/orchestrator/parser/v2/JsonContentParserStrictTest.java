package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.testkit.Requests;

import java.lang.reflect.Field;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link JsonContentParser} 的严格核查：语义正确性、内存释放安全、凭据契约、
 * 并发安全与临界区竞态。以穷举切分点钉住跨分块拼接与多字节字符解码，
 * 以反射探针钉住各终结路径的字节清理与终结标志，以手动执行器与持锁交错钉住
 * 销毁委托的确定形态，以解码中途销毁与多线程竞态钉住销毁接口的幂等、
 * 凭据共用与收尾复查契约。
 */
class JsonContentParserStrictTest {

    /** 就地执行器：提交即在调用线程执行，用于不关心线程归属的语义与释放用例。 */
    private static final MicroTaskExecutor INLINE = (task, handler) -> {
        try {
            task.run();
        } finally {
            handler.onFinally(new MicroTaskExecutor.FinallySignal(
                    MicroTaskExecutor.FinallySignal.CallbackThread.WORKER, MicroTaskExecutor.FinallyType.EXECUTED));
        }
    };

    /**
     * 手动执行器：受理的任务先留存，由用例放行，用于构造确定的临界区交错。
     * 拒绝开关打开后一律以未受理收尾。
     */
    private static final class ManualExecutor implements MicroTaskExecutor {
        private final Deque<Runnable> tasks = new ArrayDeque<>();
        private final Deque<FinallyHandler> handlers = new ArrayDeque<>();
        private boolean rejecting;
        private int submissions;

        @Override
        public void submit(Runnable task, FinallyHandler finallyHandler) {
            submissions++;
            if (rejecting) {
                finallyHandler.onFinally(new MicroTaskExecutor.FinallySignal(
                        MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER, MicroTaskExecutor.FinallyType.NOT_ACCEPT));
                return;
            }
            tasks.addLast(task);
            handlers.addLast(finallyHandler);
        }

        /** 放行已积压的任务，按受理顺序执行。 */
        void runPending() {
            while (!tasks.isEmpty()) {
                run(tasks.poll(), handlers.poll());
            }
        }

        private static void run(Runnable task, FinallyHandler handler) {
            try {
                task.run();
            } finally {
                handler.onFinally(new MicroTaskExecutor.FinallySignal(
                        MicroTaskExecutor.FinallySignal.CallbackThread.WORKER, MicroTaskExecutor.FinallyType.EXECUTED));
            }
        }
    }

    /**
     * 延迟拒绝执行器：受理时只留存收尾回调，由用例在另一线程上统一以未受理收尾，
     * 用于构造拒绝回调与销毁请求的竞态。
     */
    private static final class DeferredRejectExecutor implements MicroTaskExecutor {
        private final Deque<FinallyHandler> pending = new ArrayDeque<>();

        @Override
        public void submit(Runnable task, FinallyHandler finallyHandler) {
            pending.addLast(finallyHandler);
        }

        /** 对已留存的提交逐一送达未受理回调，在调用线程上执行。 */
        void rejectAll() {
            while (!pending.isEmpty()) {
                pending.poll().onFinally(new MicroTaskExecutor.FinallySignal(
                        MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER, MicroTaskExecutor.FinallyType.NOT_ACCEPT));
            }
        }
    }

    /**
     * 新线程执行器：每个任务在独立线程上执行，用于构造真实的跨线程临界区交错。
     * 给定起始闩时，任务执行前先放行该闩，供用例观察任务已启动。
     */
    private static MicroTaskExecutor onNewThread(CountDownLatch started) {
        return (task, handler) -> {
            Thread worker = new Thread(() -> {
                if (started != null) {
                    started.countDown();
                }
                try {
                    task.run();
                } finally {
                    handler.onFinally(new MicroTaskExecutor.FinallySignal(
                            MicroTaskExecutor.FinallySignal.CallbackThread.WORKER, MicroTaskExecutor.FinallyType.EXECUTED));
                }
            }, "json-strict-decode");
            worker.start();
        };
    }

    private static JsonContentParser parserWith(MicroTaskExecutor executor) {
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            return new JsonContentParser(head, StandardCharsets.UTF_8, executor);
        } finally {
            Requests.release(head);
        }
    }

    /** 交付一个分块并在交付返回后立即释放：钉住借用语义，解析器不得依赖分块存活。 */
    private static CompletableFuture<Void> offer(JsonContentParser parser, String text) {
        return offerBytes(parser, utf8(text));
    }

    private static CompletableFuture<Void> offerBytes(JsonContentParser parser, byte[] bytes) {
        ByteBuf buf = Unpooled.wrappedBuffer(bytes);
        try {
            return parser.offer(buf);
        } finally {
            buf.release();
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static Throwable causeOf(CompletableFuture<?> future) {
        return assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS)).getCause();
    }

    /** 取消凭据探针：以取消原因落定的凭据，get 直接抛 CancellationException 而非包装为 ExecutionException。 */
    private static CancellationException cancellationOf(CompletableFuture<?> future) {
        return assertThrows(CancellationException.class, () -> future.get(5, TimeUnit.SECONDS));
    }

    /** 落定结果探针：正常完成返回 null，异常完成返回原因（取消原因不包装）。 */
    private static Throwable outcomeOf(CompletableFuture<?> future) throws Exception {
        try {
            future.get(10, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException ex) {
            return ex.getCause();
        } catch (CancellationException ex) {
            return ex;
        }
    }

    /** 分块列表反射探针：缓存字段句柄，供高频轮询与清理断言使用。 */
    private static final Field CHUNKS_FIELD = field("chunks");

    private static final Field FINISHED_FIELD = field("finished");

    private static final Field LOCK_FIELD = field("lock");

    private static Field field(String name) {
        try {
            Field field = JsonContentParser.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("field probe failed: " + name, e);
        }
    }

    /** 反射取解析器已收集的分块列表：钉住各终结路径清空字节，不滞留请求体拷贝。 */
    private static List<?> chunksOf(JsonContentParser parser) {
        try {
            return (List<?>) CHUNKS_FIELD.get(parser);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("chunks field probe failed", e);
        }
    }

    /** 反射取终结标志：钉住各终结路径置位，此后不再有在飞工作。 */
    private static boolean finishedOf(JsonContentParser parser) {
        try {
            return FINISHED_FIELD.getBoolean(parser);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("finished field probe failed", e);
        }
    }

    /** 反射取收集状态锁：用例持锁构造解码任务阻塞在临界区入口的确定交错。 */
    private static ReentrantLock lockOf(JsonContentParser parser) {
        try {
            return (ReentrantLock) LOCK_FIELD.get(parser);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("lock field probe failed", e);
        }
    }

    private static Thread run(Runnable action) {
        Thread thread = new Thread(action);
        thread.start();
        return thread;
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("barrier wait failed", e);
        }
    }

    /** 带时限的线程汇合：漏解锁时后续操作跨线程死锁，以此守卫使回归表现为断言失败而非挂死套件。 */
    private static void joinGuarded(Thread thread) throws InterruptedException {
        thread.join(10_000);
        assertFalse(thread.isAlive(), "操作未在时限内完成，疑似临界区漏解锁");
    }

    @Nested
    class Semantics {

        @Test
        void everySplitPointOfUtf8BodyPreservesContent() {
            String body = "{\"n\":\"张三🎉\"}";
            byte[] bytes = utf8(body);
            for (int split = 0; split <= bytes.length; split++) {
                JsonContentParser parser = parserWith(INLINE);
                offerBytes(parser, Arrays.copyOfRange(bytes, 0, split));
                offerBytes(parser, Arrays.copyOfRange(bytes, split, bytes.length));
                assertEquals(body, parser.parse().join(), "切分点 " + split + " 不得截断多字节字符");
            }
        }

        @Test
        void everySplitPointOfGbkBodyPreservesContent() {
            String body = "{\"n\":\"张三\"}";
            byte[] bytes = body.getBytes(Charset.forName("GBK"));
            FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                    "application/json; charset=GBK", "", StandardCharsets.UTF_8);
            try {
                for (int split = 0; split <= bytes.length; split++) {
                    JsonContentParser parser = new JsonContentParser(head, StandardCharsets.UTF_8, INLINE);
                    offerBytes(parser, Arrays.copyOfRange(bytes, 0, split));
                    offerBytes(parser, Arrays.copyOfRange(bytes, split, bytes.length));
                    assertEquals(body, parser.parse().join(), "GBK 切分点 " + split + " 不得截断双字节字符");
                }
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void emptyChunksInterleavedAreHarmless() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "");
            offer(parser, "{\"a\"");
            offer(parser, "");
            offer(parser, ":1}");
            offer(parser, "");
            assertEquals("{\"a\":1}", parser.parse().join());
            JsonContentParser emptyOnly = parserWith(INLINE);
            offer(emptyOnly, "");
            offer(emptyOnly, "");
            assertEquals("{}", emptyOnly.parse().join());
        }

        @Test
        void shallowValidationAcceptsMalformedInnerJson() {
            // 校验只钉首尾花括号，不做完整 JSON 语法解析：内部畸形仍原样产出
            for (String body : List.of("{not json}", "{\"a\":}", "{,}")) {
                JsonContentParser parser = parserWith(INLINE);
                offer(parser, body);
                assertEquals(body, parser.parse().join());
            }
        }

        @Test
        void braceBoundaryShapes() {
            for (String accepted : List.of("{}", "{}}", "{{}")) {
                JsonContentParser parser = parserWith(INLINE);
                offer(parser, accepted);
                assertEquals(accepted, parser.parse().join());
            }
            for (String rejected : List.of("{", "}", "x{}y")) {
                JsonContentParser parser = parserWith(INLINE);
                offer(parser, rejected);
                assertInstanceOf(RequestParseException.class, causeOf(parser.parse()), "应拒绝: " + rejected);
            }
        }

        @Test
        void unicodeWhitespaceBodyBecomesEmptyObject() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, " 　\t");
            assertEquals("{}", parser.parse().join());
        }

        @Test
        void nbspWrappedObjectIsRejected() {
            // NBSP 不是 isBlank 认定的空白，也不在 trim 的去除范围：首尾校验不通过
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, " {\"a\":1} ");
            assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
        }

        @Test
        void controlCharactersAroundObjectAreTrimmed() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "\u0001{\"a\":1}\u0002");
            assertEquals("{\"a\":1}", parser.parse().join(), "trim 去除不大于 U+0020 的首尾字符");
        }

        @Test
        void bomPrefixedBodyIsRejected() {
            // BOM 既非 isBlank 认定的空白也不被 trim 去除：首字符非花括号，拒绝
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "﻿{\"a\":1}");
            assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
        }

        @Test
        void headBodyIsNeverRead() {
            FullHttpRequest head = Requests.postJson("/x", "{\"head\":true}");
            try {
                JsonContentParser parser = new JsonContentParser(head, StandardCharsets.UTF_8, INLINE);
                offer(parser, "{\"body\":1}");
                assertEquals("{\"body\":1}", parser.parse().join(), "内容只来自交付的分块，头自带的体不读");
                assertEquals(1, head.refCnt());
                assertEquals(1, head.content().refCnt(), "头消息的体不被消费也不被释放");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void contentTypeVariantsAtCreation() {
            for (String accepted : List.of("APPLICATION/JSON", "application/json; charset=UTF-8")) {
                FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x", accepted, "", StandardCharsets.UTF_8);
                try {
                    new JsonContentParser(head, StandardCharsets.UTF_8, INLINE);
                } finally {
                    Requests.release(head);
                }
            }
            for (String rejected : List.of("application/json-patch+json", "text/plain", "application/json ", "  ")) {
                // 空白与带尾随空格的类型值过不了 Netty 头校验，夹具以关闭校验的头承载
                FullHttpRequest head = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/x",
                        Unpooled.EMPTY_BUFFER, new DefaultHttpHeaders(false), new DefaultHttpHeaders(false));
                head.headers().set(HttpHeaderNames.CONTENT_TYPE, rejected);
                try {
                    assertThrows(RequestParseException.class,
                            () -> new JsonContentParser(head, StandardCharsets.UTF_8, INLINE), "应拒绝: " + rejected);
                } finally {
                    Requests.release(head);
                }
            }
            FullHttpRequest noType = Requests.get("/x");
            try {
                assertThrows(RequestParseException.class,
                        () -> new JsonContentParser(noType, StandardCharsets.UTF_8, INLINE));
            } finally {
                Requests.release(noType);
            }
        }

        @Test
        void largeBodyIsConcatenatedExactly() {
            JsonContentParser parser = parserWith(INLINE);
            String body = "{\"k\":\"" + "x".repeat(1024 * 1024) + "\"}";
            byte[] bytes = utf8(body);
            for (int offset = 0; offset < bytes.length; offset += 64 * 1024) {
                offerBytes(parser, Arrays.copyOfRange(bytes, offset, Math.min(offset + 64 * 1024, bytes.length)));
            }
            assertEquals(body, parser.parse().join());
        }

        @Test
        void readerIndexAndWriterIndexWindowIsCopiedExactly() {
            JsonContentParser parser = parserWith(INLINE);
            byte[] body = utf8("{\"a\":1}");
            ByteBuf buf = Unpooled.buffer();
            buf.writeBytes(utf8("XXX"));
            buf.writeBytes(body);
            buf.writeBytes(utf8("YYY"));
            buf.readerIndex(3);
            buf.writerIndex(3 + body.length);
            try {
                parser.offer(buf).join();
            } finally {
                buf.release();
            }
            assertEquals("{\"a\":1}", parser.parse().join(), "只拷贝可读窗口，前后残留字节不入内容");
        }

        @Test
        void compositeChunkIsCopiedWhole() {
            JsonContentParser parser = parserWith(INLINE);
            CompositeByteBuf composite = Unpooled.compositeBuffer();
            composite.addComponent(true, Unpooled.wrappedBuffer(utf8("{\"a\"")));
            composite.addComponent(true, Unpooled.wrappedBuffer(utf8(":1}")));
            try {
                parser.offer(composite).join();
            } finally {
                composite.release();
            }
            assertEquals("{\"a\":1}", parser.parse().join());
        }
    }

    @Nested
    class MemoryRelease {

        @Test
        void chunksClearedAfterSuccessfulDecode() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "{\"a\":1}");
            assertEquals("{\"a\":1}", parser.parse().join());
            assertTrue(chunksOf(parser).isEmpty(), "解码收尾后不滞留请求体拷贝");
        }

        @Test
        void chunksClearedAfterFailedDecode() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "[1,2]");
            assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
            assertTrue(chunksOf(parser).isEmpty(), "失败收尾同样清空字节");
            assertTrue(finishedOf(parser));
        }

        @Test
        void chunksClearedAfterDestroyBeforeParse() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "{\"a\":1}");
            assertTrue(parser.destroy().isDone());
            assertTrue(chunksOf(parser).isEmpty(), "销毁丢弃已收集字节");
            assertTrue(finishedOf(parser));
        }

        @Test
        void chunksClearedAfterRejection() {
            ManualExecutor executor = new ManualExecutor();
            executor.rejecting = true;
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
            assertTrue(chunksOf(parser).isEmpty(), "拒绝路径就地清空字节");
            assertTrue(finishedOf(parser));
            assertTrue(parser.destroy().isDone(), "拒绝已清理，销毁凭据已落定");
        }

        @Test
        void chunksClearedAfterDelegatedDestroy() {
            ManualExecutor executor = new ManualExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            parser.parse();
            CompletableFuture<Void> destroyed = parser.destroy();
            assertFalse(destroyed.isDone());
            assertFalse(chunksOf(parser).isEmpty(), "委托窗口内字节仍由在飞任务持有");
            executor.runPending();
            assertTrue(destroyed.isDone());
            assertTrue(chunksOf(parser).isEmpty());
            assertTrue(finishedOf(parser));
        }

        @Test
        void directChunkUntouchedAfterOfferAndDestroy() {
            JsonContentParser parser = parserWith(INLINE);
            ByteBuf direct = Unpooled.directBuffer(3);
            direct.writeBytes(utf8("abc"));
            try {
                parser.offer(direct).join();
                assertEquals(1, direct.refCnt(), "解析器不 retain 直接内存分块");
                assertEquals(0, direct.readerIndex());
                assertEquals(3, direct.readableBytes());
                parser.destroy().join();
                assertEquals(1, direct.refCnt(), "销毁不触碰交付方的分块");
                assertEquals(0, direct.readerIndex());
                assertEquals(3, direct.readableBytes());
            } finally {
                direct.release();
            }
        }
    }

    @Nested
    class Contracts {

        @Test
        void cancellationIsNotWrappedByGet() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "{\"a\":1}");
            parser.destroy().join();
            CancellationException content = cancellationOf(parser.parse());
            assertEquals("json content parser destroyed", content.getMessage());
            ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
            try {
                assertSame(content, cancellationOf(parser.offer(late)), "迟到分块与内容共用同一取消原因");
            } finally {
                late.release();
            }
        }

        @Test
        void lateOfferAfterDestroyAndParseFailsWithCancel() {
            // 销毁先于取内容：inputEnded 随后置位，offer 仍须先查销毁请求，以取消原因落定
            JsonContentParser parser = parserWith(INLINE);
            parser.destroy().join();
            CancellationException cause = cancellationOf(parser.parse());
            ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
            try {
                assertSame(cause, cancellationOf(parser.offer(late)),
                        "销毁与输入结束同时成立时，销毁守卫优先于输入结束守卫");
            } finally {
                late.release();
            }
        }

        @Test
        void destroyAfterDecodeFailureKeepsFailureCause() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "[1,2]");
            CompletableFuture<Object> content = parser.parse();
            Throwable cause = causeOf(content);
            assertEquals(StatusLine.BAD_REQUEST, assertInstanceOf(RequestParseException.class, cause).getStatus());
            CompletableFuture<Void> destroyed = parser.destroy();
            assertTrue(destroyed.isDone());
            assertSame(destroyed, parser.destroy());
            assertSame(cause, causeOf(content), "销毁不改写解码失败原因");
        }

        @Test
        void parseAfterDestroySubmitsNothing() {
            ManualExecutor executor = new ManualExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            parser.destroy().join();
            cancellationOf(parser.parse());
            assertEquals(0, executor.submissions, "销毁后取内容不再提交解码任务");
        }

        @Test
        void repeatedParseDuringDeferredWindowSubmitsOnce() {
            ManualExecutor executor = new ManualExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            CompletableFuture<Object> first = parser.parse();
            assertSame(first, parser.parse());
            assertSame(first, parser.parse());
            assertEquals(1, executor.submissions);
            assertFalse(first.isDone());
            executor.runPending();
            assertEquals("{\"a\":1}", first.join());
        }

        @Test
        void lateOfferAfterFailureCompletesNormally() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "[1,2]");
            assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
            ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
            try {
                CompletableFuture<Void> signal = parser.offer(late);
                assertTrue(signal.isDone());
                assertFalse(signal.isCompletedExceptionally(), "输入已结束，迟到分块凭据立即正常完成");
            } finally {
                late.release();
            }
        }

        @Test
        void nullChunkAfterDestroyStillThrowsNpe() {
            JsonContentParser parser = parserWith(INLINE);
            parser.destroy().join();
            NullPointerException ex = assertThrows(NullPointerException.class, () -> parser.offer(null));
            assertEquals("chunk can not be null", ex.getMessage());
        }

        @Test
        void constructorNullChecks() {
            FullHttpRequest head = Requests.postJson("/x", "{}");
            try {
                assertEquals("head can not be null", assertThrows(NullPointerException.class,
                        () -> new JsonContentParser(null, StandardCharsets.UTF_8, INLINE)).getMessage());
                assertEquals("defaultCharset can not be null", assertThrows(NullPointerException.class,
                        () -> new JsonContentParser(head, null, INLINE)).getMessage());
                assertEquals("offloadExecutor can not be null", assertThrows(NullPointerException.class,
                        () -> new JsonContentParser(head, StandardCharsets.UTF_8, null)).getMessage());
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyCredentialSettlesAfterResourcesAndSignalsInline() {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "{\"a\":1}");
            AtomicBoolean probe = new AtomicBoolean();
            parser.destroy().whenComplete((v, ex) ->
                    probe.set(chunksOf(parser).isEmpty() && parser.parse().isDone()));
            assertTrue(probe.get(), "销毁凭据落定瞬间字节已清理且内容凭据已落定");
        }

        @Test
        void destroyCredentialSettlesAfterResourcesAndSignalsDelegated() {
            ManualExecutor executor = new ManualExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            CompletableFuture<Object> content = parser.parse();
            CompletableFuture<Void> destroyed = parser.destroy();
            AtomicBoolean probe = new AtomicBoolean();
            destroyed.whenComplete((v, ex) -> probe.set(chunksOf(parser).isEmpty() && content.isDone()));
            assertFalse(probe.get());
            executor.runPending();
            assertTrue(probe.get(), "委托收尾先清理字节并落定内容，再落定销毁凭据");
        }
    }

    @Nested
    class Concurrency {

        @Test
        void concurrentOffersCollectEveryByte() throws InterruptedException {
            JsonContentParser parser = parserWith(INLINE);
            offer(parser, "{");
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                threads.add(run(() -> {
                    for (int i = 0; i < 100; i++) {
                        offer(parser, "x").join();
                    }
                }));
            }
            for (Thread thread : threads) {
                joinGuarded(thread);
            }
            offer(parser, "}");
            assertEquals("{" + "x".repeat(800) + "}", parser.parse().join(), "并发交付的字节一个不丢");
        }

        @Test
        void concurrentParseSubmitsExactlyOnce() throws InterruptedException {
            ManualExecutor executor = new ManualExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            CyclicBarrier barrier = new CyclicBarrier(8);
            AtomicReferenceArray<CompletableFuture<Object>> credentials = new AtomicReferenceArray<>(8);
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int idx = t;
                threads.add(run(() -> {
                    await(barrier);
                    credentials.set(idx, parser.parse());
                }));
            }
            for (Thread thread : threads) {
                joinGuarded(thread);
            }
            for (int i = 1; i < 8; i++) {
                assertSame(credentials.get(0), credentials.get(i), "并发取内容共用同一凭据");
            }
            assertEquals(1, executor.submissions, "解码任务至多提交一次");
            executor.runPending();
            assertEquals("{\"a\":1}", credentials.get(0).join());
        }

        @Test
        void concurrentDestroySharesSignal() throws InterruptedException {
            JsonContentParser parser = parserWith(INLINE);
            CyclicBarrier barrier = new CyclicBarrier(8);
            AtomicReferenceArray<CompletableFuture<Void>> signals = new AtomicReferenceArray<>(8);
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int idx = t;
                threads.add(run(() -> {
                    await(barrier);
                    signals.set(idx, parser.destroy());
                }));
            }
            for (Thread thread : threads) {
                joinGuarded(thread);
            }
            for (int i = 0; i < 8; i++) {
                assertSame(signals.get(0), signals.get(i));
                assertTrue(signals.get(i).isDone());
            }
        }

        @Test
        void destroyRacingOffersAndParseNeverHangs() throws Exception {
            for (int round = 0; round < 100; round++) {
                JsonContentParser parser = parserWith(onNewThread(null));
                offer(parser, "{");
                offer(parser, "}");
                CyclicBarrier barrier = new CyclicBarrier(5);
                AtomicReferenceArray<CompletableFuture<Void>> signals = new AtomicReferenceArray<>(3);
                AtomicReference<CompletableFuture<Object>> content = new AtomicReference<>();
                AtomicReference<CompletableFuture<Void>> destroyed = new AtomicReference<>();
                List<Thread> threads = new ArrayList<>();
                for (int t = 0; t < 3; t++) {
                    int idx = t;
                    threads.add(run(() -> {
                        await(barrier);
                        signals.set(idx, offer(parser, "x"));
                    }));
                }
                threads.add(run(() -> {
                    await(barrier);
                    content.set(parser.parse());
                }));
                threads.add(run(() -> {
                    await(barrier);
                    destroyed.set(parser.destroy());
                }));
                for (Thread thread : threads) {
                    joinGuarded(thread);
                }
                // 销毁凭据落定即全部清理完成，此后一切凭据必已落定
                destroyed.get().get(10, TimeUnit.SECONDS);
                for (int i = 0; i < 3; i++) {
                    assertTrue(signals.get(i).isDone(), "第 " + round + " 轮分块凭据未落定");
                }
                assertTrue(content.get().isDone(), "第 " + round + " 轮内容凭据未落定");
                assertTrue(chunksOf(parser).isEmpty(), "第 " + round + " 轮字节未清理");
                assertTrue(finishedOf(parser), "第 " + round + " 轮终结标志未置位");
            }
        }

        @Test
        void destroyRacingRejectionAlwaysSettles() throws Exception {
            for (int round = 0; round < 100; round++) {
                DeferredRejectExecutor executor = new DeferredRejectExecutor();
                JsonContentParser parser = parserWith(executor);
                offer(parser, "{");
                offer(parser, "}");
                CompletableFuture<Object> content = parser.parse();
                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicReference<CompletableFuture<Void>> destroyed = new AtomicReference<>();
                Thread destroyer = run(() -> {
                    await(barrier);
                    destroyed.set(parser.destroy());
                });
                Thread rejecter = run(() -> {
                    await(barrier);
                    executor.rejectAll();
                });
                joinGuarded(destroyer);
                joinGuarded(rejecter);
                destroyed.get().get(10, TimeUnit.SECONDS);
                assertTrue(content.isDone(), "第 " + round + " 轮内容凭据未落定");
                Throwable cause = outcomeOf(content);
                assertTrue(cause instanceof CancellationException || cause instanceof RequestParseException,
                        "第 " + round + " 轮落定原因非法: " + cause);
                assertTrue(chunksOf(parser).isEmpty(), "第 " + round + " 轮字节未清理");
                assertTrue(finishedOf(parser), "第 " + round + " 轮终结标志未置位");
            }
        }

        @Test
        void offersRacingParseAlwaysSettle() throws Exception {
            for (int round = 0; round < 50; round++) {
                JsonContentParser parser = parserWith(onNewThread(null));
                offer(parser, "{");
                offer(parser, "}");
                CyclicBarrier barrier = new CyclicBarrier(5);
                AtomicReferenceArray<CompletableFuture<Void>> signals = new AtomicReferenceArray<>(4);
                AtomicReference<CompletableFuture<Object>> content = new AtomicReference<>();
                List<Thread> threads = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    int idx = t;
                    threads.add(run(() -> {
                        await(barrier);
                        signals.set(idx, offer(parser, "x"));
                    }));
                }
                threads.add(run(() -> {
                    await(barrier);
                    content.set(parser.parse());
                }));
                for (Thread thread : threads) {
                    joinGuarded(thread);
                }
                Throwable cause = outcomeOf(content.get());
                assertTrue(cause == null || cause instanceof RequestParseException,
                        "第 " + round + " 轮落定原因非法: " + cause);
                for (int i = 0; i < 4; i++) {
                    assertTrue(signals.get(i).isDone(), "第 " + round + " 轮分块凭据未落定");
                }
                assertTrue(chunksOf(parser).isEmpty(), "第 " + round + " 轮字节未清理");
            }
        }
    }

    @Nested
    class CriticalSectionRaces {

        @Test
        void destroyWhileDecodeBlockedAtStartIsDelegated() throws Exception {
            JsonContentParser parser = parserWith(onNewThread(null));
            offer(parser, "{\"a\":1}");
            ReentrantLock lock = lockOf(parser);
            CompletableFuture<Object> content;
            CompletableFuture<Void> destroyed;
            lock.lock();
            try {
                // 用例持锁：解码任务阻塞在临界区入口，销毁请求先于解码的观察点落位
                content = parser.parse();
                destroyed = parser.destroy();
                assertFalse(destroyed.isDone(), "有在飞任务时销毁委托，不就地落定");
                assertFalse(content.isDone());
            } finally {
                lock.unlock();
            }
            destroyed.get(10, TimeUnit.SECONDS);
            cancellationOf(content);
            assertTrue(chunksOf(parser).isEmpty());
            assertTrue(finishedOf(parser));
        }

        @Test
        void destroyDuringActiveDecodeCancelsContent() throws Exception {
            byte[] bytes = utf8("{\"k\":\"" + "x".repeat(16 * 1024 * 1024) + "\"}");
            for (int round = 0; round < 20; round++) {
                CountDownLatch started = new CountDownLatch(1);
                JsonContentParser parser = parserWith(onNewThread(started));
                for (int offset = 0; offset < bytes.length; offset += 64 * 1024) {
                    offerBytes(parser, Arrays.copyOfRange(bytes, offset, Math.min(offset + 64 * 1024, bytes.length)));
                }
                CompletableFuture<Object> content = parser.parse();
                assertTrue(started.await(10, TimeUnit.SECONDS));
                // 分块列表被清空即解码任务已过首个临界区、正在锁外解码：此时销毁必命中收尾复查
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!chunksOf(parser).isEmpty()) {
                    if (System.nanoTime() > deadline) {
                        fail("解码任务未在时限内进入解码阶段");
                    }
                    Thread.onSpinWait();
                }
                CompletableFuture<Void> destroyed = parser.destroy();
                destroyed.get(10, TimeUnit.SECONDS);
                cancellationOf(content);
                assertTrue(chunksOf(parser).isEmpty());
                assertTrue(finishedOf(parser));
                // 收尾在解码线程上执行：后续操作跨线程取锁，漏解锁在此表现为守卫失败
                Thread follower = run(() -> {
                    try {
                        outcomeOf(offerBytes(parser, new byte[0]));
                        outcomeOf(parser.parse());
                    } catch (Exception e) {
                        throw new AssertionError("follow-up operation failed", e);
                    }
                });
                joinGuarded(follower);
            }
        }

        @Test
        void rejectionFinalizesDelegatedDestroy() {
            DeferredRejectExecutor executor = new DeferredRejectExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            CompletableFuture<Object> content = parser.parse();
            CompletableFuture<Void> destroyed = parser.destroy();
            assertFalse(destroyed.isDone(), "任务已提交未收尾，销毁先行委托");
            executor.rejectAll();
            assertTrue(destroyed.isDone(), "拒绝收尾落定销毁凭据");
            Throwable cause = causeOf(content);
            RequestParseException ex = assertInstanceOf(RequestParseException.class, cause);
            assertEquals(StatusLine.SERVICE_UNAVAILABLE, ex.getStatus());
            assertEquals("json body parsing task is not accepted", ex.getMessage());
            assertTrue(chunksOf(parser).isEmpty());
            assertTrue(finishedOf(parser));
            ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
            try {
                cancellationOf(parser.offer(late));
            } finally {
                late.release();
            }
        }

        @Test
        void lateOfferAndRepeatedDestroyDuringDelegatedWindow() {
            ManualExecutor executor = new ManualExecutor();
            JsonContentParser parser = parserWith(executor);
            offer(parser, "{\"a\":1}");
            CompletableFuture<Object> content = parser.parse();
            CompletableFuture<Void> destroyed = parser.destroy();
            assertFalse(destroyed.isDone());
            assertSame(destroyed, parser.destroy(), "委托窗口内重复销毁共用未落定凭据");
            assertSame(content, parser.parse(), "委托窗口内取内容返回同一凭据");
            assertEquals(1, executor.submissions);
            ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
            try {
                cancellationOf(parser.offer(late));
            } finally {
                late.release();
            }
            assertFalse(content.isDone());
            executor.runPending();
            assertTrue(destroyed.isDone());
            cancellationOf(content);
        }

        @Test
        void decodeFinalizeLockIsReleasedForOtherThreads() throws Exception {
            JsonContentParser parser = parserWith(onNewThread(null));
            offer(parser, "{\"a\":1}");
            assertEquals("{\"a\":1}", parser.parse().get(10, TimeUnit.SECONDS));
            // 收尾在解码线程上执行：销毁与后续操作都在别的线程取锁，漏解锁在此表现为守卫失败
            Thread destroyer = run(() -> {
                try {
                    parser.destroy().get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError("destroy failed", e);
                }
            });
            joinGuarded(destroyer);
            Thread follower = run(() -> {
                try {
                    outcomeOf(offerBytes(parser, new byte[0]));
                    outcomeOf(parser.parse());
                } catch (Exception e) {
                    throw new AssertionError("follow-up operation failed", e);
                }
            });
            joinGuarded(follower);
        }
    }
}