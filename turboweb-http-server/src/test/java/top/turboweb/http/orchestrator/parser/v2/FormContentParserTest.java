package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.BoundedMicroTaskExecutor;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.MultipartFile;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.testkit.Requests;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FormContentParser} 的带状态解析：分块消化凭据的落定时机与串行喂入、
 * 解码与销毁的线程归属、失败与拒绝路径的凭据收口，以及表单字段与文件归档口径。
 */
class FormContentParserTest {

    /** multipart 夹具：一个普通字段 k 与一个文件字段 doc。 */
    private static final String MULTIPART_BODY =
            "--T\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\nv\r\n"
                    + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"a.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\nhello\r\n--T--\r\n";

    /** 就地执行器：提交即在调用线程执行，用于不关心线程归属的内容口径用例。 */
    private static final MicroTaskExecutor INLINE = (task, handler) -> {
        try {
            task.run();
        } finally {
            handler.onFinally(new MicroTaskExecutor.FinallySignal(
                    MicroTaskExecutor.FinallySignal.CallbackThread.WORKER, MicroTaskExecutor.FinallyType.EXECUTED));
        }
    };

    /**
     * 手动执行器：受理的任务先留存，由用例放行，用于观察凭据在喂入前后的落定状态。
     * 放行开关打开后新提交就地执行；拒绝开关打开后一律以未受理收尾。
     */
    private static final class ManualExecutor implements MicroTaskExecutor {
        private final Deque<Runnable> tasks = new ArrayDeque<>();
        private final Deque<FinallyHandler> handlers = new ArrayDeque<>();
        private boolean rejecting;
        private boolean open;
        private int submissions;

        @Override
        public void submit(Runnable task, FinallyHandler finallyHandler) {
            submissions++;
            if (rejecting) {
                finallyHandler.onFinally(new MicroTaskExecutor.FinallySignal(
                        MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER, MicroTaskExecutor.FinallyType.NOT_ACCEPT));
                return;
            }
            if (open) {
                run(task, finallyHandler);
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

    private static FormContentParser parser(FullHttpRequest head, MicroTaskExecutor executor) {
        return new FormContentParser(head, StandardCharsets.UTF_8, executor, DefaultHttpDataFactory.MINSIZE);
    }

    private static FullHttpRequest formHead() {
        return Requests.postForm("/x", "");
    }

    private static FullHttpRequest multipartHead() {
        return Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T",
                MULTIPART_BODY, StandardCharsets.UTF_8);
    }

    /** 交付一个分块并在交付返回后立即释放：钉住借用语义，解析器不得依赖分块存活。 */
    private static CompletableFuture<Void> offer(HttpContentParser parser, String bytes) {
        return offerBytes(parser, bytes.getBytes(StandardCharsets.UTF_8));
    }

    private static CompletableFuture<Void> offerBytes(HttpContentParser parser, byte[] bytes) {
        ByteBuf buf = Unpooled.wrappedBuffer(bytes);
        try {
            return parser.offer(buf);
        } finally {
            buf.release();
        }
    }

    private static Throwable causeOf(CompletableFuture<?> future) {
        return assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS)).getCause();
    }

    /**
     * 取内容凭据并放行卸载任务：取内容不阻塞调用线程，
     * 卸载完成前凭据不得落定，放行后凭据按时落定。
     */
    private static Object parseWithManual(FormContentParser parser, ManualExecutor executor) throws Exception {
        CompletableFuture<Object> pending = parser.parse();
        assertFalse(pending.isDone(), "卸载任务尚未执行时内容凭据不落定");
        executor.open = true;
        executor.runPending();
        return pending.get(5, TimeUnit.SECONDS);
    }

    @Test
    void nullHeadIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new FormContentParser(null, StandardCharsets.UTF_8, INLINE, DefaultHttpDataFactory.MINSIZE));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void nullDefaultCharsetIsRejected() {
        FullHttpRequest head = formHead();
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> new FormContentParser(head, null, INLINE, DefaultHttpDataFactory.MINSIZE));
            assertEquals("defaultCharset can not be null", ex.getMessage());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nullOffloadExecutorIsRejected() {
        FullHttpRequest head = formHead();
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> new FormContentParser(head, StandardCharsets.UTF_8, null, DefaultHttpDataFactory.MINSIZE));
            assertEquals("offloadExecutor can not be null", ex.getMessage());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nonFormContentTypeIsRejected() {
        FullHttpRequest json = Requests.postJson("/x", "{}");
        FullHttpRequest none = Requests.get("/x");
        try {
            RequestParseException ex = assertThrows(RequestParseException.class, () -> parser(json, INLINE));
            assertEquals("contentType is not application/x-www-form-urlencoded or multipart/form-data", ex.getMessage());
            assertEquals(StatusLine.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
            assertThrows(RequestParseException.class, () -> parser(none, INLINE));
        } finally {
            Requests.release(json);
            Requests.release(none);
        }
    }

    @Test
    void decoderConstructionFailurePropagates() {
        // boundary 段附带的 charset 名非法：解码器构造期即拒绝，残留数据由工厂清理分支收尾
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/up",
                "multipart/form-data; boundary=T; charset=bad name!", MULTIPART_BODY, StandardCharsets.UTF_8);
        try {
            assertThrows(HttpPostRequestDecoder.ErrorDataDecoderException.class, () -> parser(head, INLINE));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nullChunkIsRejected() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            NullPointerException ex = assertThrows(NullPointerException.class, () -> parser.offer(null));
            assertEquals("chunk can not be null", ex.getMessage());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void offerLeavesChunkUntouched() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, new ManualExecutor());
            ByteBuf chunk = Unpooled.wrappedBuffer("a=1".getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
                assertEquals(1, chunk.refCnt(), "解析器不 retain 分块，释放义务仍归交付方");
                assertEquals(0, chunk.readerIndex(), "拷贝不移动读指针");
                assertEquals(3, chunk.readableBytes(), "分块可读字节原样保留");
            } finally {
                chunk.release();
            }
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void signalCompletesOnlyAfterChunkIsFed() throws Exception {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        try {
            FormContentParser parser = parser(head, executor);
            CompletableFuture<Void> first = offer(parser, "name=ali");
            CompletableFuture<Void> second = offer(parser, "ce&age=30");

            assertFalse(first.isDone(), "卸载任务未执行前首块凭据不落定");
            assertFalse(second.isDone(), "卸载任务未执行前次块凭据不落定");
            assertEquals(1, executor.submissions, "在飞排空任务至多一个，后续分块只入队");

            executor.open = true;
            executor.runPending();

            assertTrue(first.isDone());
            assertTrue(second.isDone());
            assertFalse(first.isCompletedExceptionally());
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of("alice"), content.formParams().get("name"), "分块按到达顺序喂入，字段跨块拼合");
            assertEquals(List.of("30"), content.formParams().get("age"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void chunksSurviveDeliveryRelease() throws Exception {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        try {
            FormContentParser parser = parser(head, executor);
            // 交付返回即释放分块，卸载任务此后才执行：解析只依赖调用内拷出的字节
            offer(parser, "a=1&b=2");
            FormRequestMessage.FormData content = assertInstanceOf(
                    FormRequestMessage.FormData.class, parseWithManual(parser, executor));
            assertEquals(List.of("1"), content.formParams().get("a"));
            assertEquals(List.of("2"), content.formParams().get("b"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void parseWaitsForOffloadCompletion() throws Exception {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        try {
            FormContentParser parser = parser(head, executor);
            offer(parser, "a=1");
            FormRequestMessage.FormData content = assertInstanceOf(
                    FormRequestMessage.FormData.class, parseWithManual(parser, executor));
            assertEquals(List.of("1"), content.formParams().get("a"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void repeatedParseSharesOneSignal() throws Exception {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        try {
            FormContentParser parser = parser(head, executor);
            offer(parser, "a=1");
            CompletableFuture<Object> first = parser.parse();
            assertFalse(first.isDone(), "卸载未执行时内容凭据不落定，取内容不阻塞调用线程");
            assertSame(first, parser.parse(), "重复取内容返回同一凭据，不重复收尾");
            assertEquals(1, executor.submissions, "重复取内容不重复提交排空任务");

            executor.open = true;
            executor.runPending();

            assertEquals(List.of("1"), assertInstanceOf(
                    FormRequestMessage.FormData.class, first.get(5, TimeUnit.SECONDS)).formParams().get("a"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void emptyBodyProducesEmptyForm() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertTrue(content.formParams().isEmpty(), "无分块交付时产出空字段归档");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void emptyChunkIsAccepted() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            CompletableFuture<Void> signal = offerBytes(parser, new byte[0]);
            assertFalse(signal.isCompletedExceptionally(), "空块不判为失败");
            offer(parser, "a=1");
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of("1"), content.formParams().get("a"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void decodingRunsOnOffloadThread() throws Exception {
        FullHttpRequest head = formHead();
        BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-offload-test", 1, 16);
        AtomicReference<String> workerName = new AtomicReference<>();
        MicroTaskExecutor recording = (task, handler) -> offload.submit(() -> {
            workerName.set(Thread.currentThread().getName());
            task.run();
        }, handler);
        try {
            FormContentParser parser = parser(head, recording);
            offer(parser, "a=1").get(5, TimeUnit.SECONDS);
            assertNotNull(workerName.get(), "解码任务确实提交到了卸载执行器");
            assertNotEquals(Thread.currentThread().getName(), workerName.get(), "解码不在交付线程上执行");
            assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
        } finally {
            Requests.release(head);
            offload.close();
        }
    }

    @Test
    void parseOnVirtualThreadReturnsContentWhileChunksAreFed() throws Exception {
        // 取内容方跑在虚拟线程上：与卸载线程争用收集状态锁、等待收尾凭据期间仍按时返回
        FullHttpRequest head = formHead();
        BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-offload-virtual", 1, 64);
        try {
            FormContentParser parser = parser(head, offload);
            for (int i = 0; i < 64; i++) {
                offer(parser, "k" + i + "=v" + i + "&");
            }
            AtomicReference<Object> content = new AtomicReference<>();
            AtomicReference<Boolean> onVirtualThread = new AtomicReference<>();
            Thread caller = Thread.ofVirtual().start(() -> {
                onVirtualThread.set(Thread.currentThread().isVirtual());
                content.set(parser.parse().join());
            });
            caller.join(5000);

            assertFalse(caller.isAlive(), "取内容在虚拟线程上按时返回");
            assertEquals(Boolean.TRUE, onVirtualThread.get());
            FormRequestMessage.FormData form =
                    assertInstanceOf(FormRequestMessage.FormData.class, content.get());
            assertEquals(64, form.formParams().size(), "并发交付的分块全部归档");
            assertEquals(List.of("v63"), form.formParams().get("k63"));
        } finally {
            Requests.release(head);
            offload.close();
        }
    }

    @Test
    void repeatedFieldNameAccumulatesValues() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            offer(parser, "tag=a&tag=b&tag=c");
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of("a", "b", "c"), content.formParams().get("tag"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void headCarryingBodyIsNotDecodedTwice() {
        // 整块请求作为请求头到达时其自带请求体：解码器只收头视图，体只经逐块喂入解码一遍
        FullHttpRequest head = Requests.postForm("/x", "a=1&a=2");
        try {
            FormContentParser parser = parser(head, INLINE);
            offer(parser, "a=1&a=2");
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of("1", "2"), content.formParams().get("a"), "同名字段只按请求体出现次数归档");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void charsetComesFromContentTypeHeader() {
        // 张三 的 GBK 百分号编码：%D5%C5 为张、%C8%FD 为三
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                "application/x-www-form-urlencoded; charset=GBK", "n=%D5%C5%C8%FD", StandardCharsets.UTF_8);
        try {
            FormContentParser parser = parser(head, INLINE);
            offer(parser, "n=%D5%C5%C8%FD");
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of("张三"), content.formParams().get("n"), "解码按头声明的字符集");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void charsetFallsBackToGivenDefault() {
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                "application/x-www-form-urlencoded", "n=%D5%C5%C8%FD", StandardCharsets.UTF_8);
        try {
            FormContentParser parser = new FormContentParser(
                    head, Charset.forName("GBK"), INLINE, DefaultHttpDataFactory.MINSIZE);
            offer(parser, "n=%D5%C5%C8%FD");
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of("张三"), content.formParams().get("n"), "头不带 charset 段时回落缺省字符集");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void longFieldSpanningChunksIsAccepted() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            String value = "x".repeat(4096);
            byte[] body = ("n=" + value).getBytes(StandardCharsets.UTF_8);
            offerBytes(parser, Arrays.copyOfRange(body, 0, 1500));
            offerBytes(parser, Arrays.copyOfRange(body, 1500, 3000));
            offerBytes(parser, Arrays.copyOfRange(body, 3000, body.length));
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of(value), content.formParams().get("n"), "跨分块的长字段完整归档");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void tinyDiskThresholdStillParsesLongField() {
        // 磁盘驻留阈值取 1 字节：长字段转临时文件承载，归档结果与内存驻留一致
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = new FormContentParser(head, StandardCharsets.UTF_8, INLINE, 1);
            String value = "y".repeat(8192);
            offer(parser, "n=" + value);
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
            assertEquals(List.of(value), content.formParams().get("n"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void urlencodedContentHasNoCloseObligation() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            offer(parser, "a=1");
            Object content = parser.parse().join();
            assertFalse(content instanceof FormRequestMessage.MultipartFormData, "urlencoded 不产出多部分内容");
            assertFalse(content instanceof AutoCloseable, "普通表单字段为堆上字符串，内容对象不背负关闭义务");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void multipartProducesMultipartContent() throws Exception {
        FullHttpRequest head = multipartHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            offer(parser, MULTIPART_BODY);
            FormRequestMessage.MultipartFormData content =
                    assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
            assertEquals(List.of("v"), content.formParams().get("k"));
            List<MultipartFile> docs = content.formFiles().get("doc");
            assertEquals(1, docs.size());
            assertEquals("a.txt", docs.getFirst().filename());
            assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), docs.getFirst().readAll());
            parser.destroy();
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void multipartBoundarySplitAcrossChunksIsParsed() {
        FullHttpRequest head = multipartHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            byte[] body = MULTIPART_BODY.getBytes(StandardCharsets.UTF_8);
            offerBytes(parser, Arrays.copyOfRange(body, 0, 2));
            offerBytes(parser, Arrays.copyOfRange(body, 2, 60));
            offerBytes(parser, Arrays.copyOfRange(body, 60, body.length));
            FormRequestMessage.MultipartFormData content =
                    assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
            assertEquals(List.of("v"), content.formParams().get("k"));
            assertEquals(1, content.formFiles().get("doc").size(), "边界跨分块仍只识别出一个文件段");
            parser.destroy();
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void multipartContentSurvivesHeadRelease() throws Exception {
        FullHttpRequest head = multipartHead();
        FormContentParser parser = parser(head, INLINE);
        offer(parser, MULTIPART_BODY);
        FormRequestMessage.MultipartFormData content =
                assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
        Requests.release(head);
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),
                content.formFiles().get("doc").getFirst().readAll(), "上传数据体由解析器持有，不依赖请求头存活");
        parser.destroy();
    }

    @Test
    void feedFailureFailsSignalAndParse() {
        // %zz 非合法百分号编码，其后随分隔符使该字段在喂入中途即完成解码：喂入阶段就失败
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            CompletableFuture<Void> signal = offer(parser, "n=%zz&a=1");
            assertTrue(signal.isCompletedExceptionally(), "喂入失败的块凭据异常落定");
            Throwable cause = causeOf(signal);
            assertInstanceOf(HttpPostRequestDecoder.ErrorDataDecoderException.class, cause);
            CompletableFuture<Object> content = parser.parse();
            assertTrue(content.isCompletedExceptionally(), "喂入失败后内容凭据异常落定");
            assertSame(cause, causeOf(content), "内容凭据落定的是同一个失败原因，不额外包装");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void archiveFailureFailsParseOnly() {
        // 未收齐的字段在喂入阶段不判错：失败落在收尾，块凭据正常完成而内容凭据异常完成
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            CompletableFuture<Void> signal = offer(parser, "n=%zz");
            assertTrue(signal.isDone());
            assertFalse(signal.isCompletedExceptionally(), "喂入本身成功，块凭据正常落定");
            assertInstanceOf(HttpPostRequestDecoder.ErrorDataDecoderException.class, causeOf(parser.parse()));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void offerAfterFailureFailsWithSameCause() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            Throwable cause = causeOf(offer(parser, "n=%zz&a=1"));
            CompletableFuture<Void> late = offer(parser, "&b=2");
            assertTrue(late.isCompletedExceptionally(), "失败后到达的分块不再收集");
            assertSame(cause, causeOf(late), "后续凭据以首个失败原因落定");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void failureAbandonsQueuedChunkSignals() throws Exception {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        try {
            FormContentParser parser = parser(head, executor);
            CompletableFuture<Void> bad = offer(parser, "n=%zz&a=1");
            CompletableFuture<Void> queued = offer(parser, "&b=2");
            assertFalse(queued.isDone(), "卸载未执行时后随分块仍在队列中");

            executor.open = true;
            executor.runPending();

            assertTrue(bad.isCompletedExceptionally());
            assertTrue(queued.isCompletedExceptionally(), "失败收尾时未喂入的残块凭据一并异常落定");
            assertSame(causeOf(bad), causeOf(queued));
            assertInstanceOf(HttpPostRequestDecoder.ErrorDataDecoderException.class, causeOf(parser.parse()));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void offerAfterInputEndedCompletesImmediately() {
        FullHttpRequest head = formHead();
        try {
            FormContentParser parser = parser(head, INLINE);
            offer(parser, "a=1");
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());

            CompletableFuture<Void> late = offer(parser, "&b=2");
            assertTrue(late.isDone(), "输入结束后到达的分块凭据立即完成");
            assertFalse(late.isCompletedExceptionally());
            assertEquals(List.of("1"), content.formParams().get("a"));
            assertNull(content.formParams().get("b"), "输入结束后到达的字节不再归档");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void offloadRejectionFailsSignalAndParse() {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        executor.rejecting = true;
        try {
            FormContentParser parser = parser(head, executor);
            CompletableFuture<Void> signal = offer(parser, "a=1");

            assertTrue(signal.isCompletedExceptionally(), "卸载未受理时凭据就地异常落定，交付方不会永等");
            RequestParseException signalCause = assertInstanceOf(RequestParseException.class, causeOf(signal));
            assertEquals(StatusLine.SERVICE_UNAVAILABLE, signalCause.getStatus());

            RequestParseException thrown = assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
            assertEquals("form body parsing task is not accepted", thrown.getMessage());
            assertEquals(StatusLine.SERVICE_UNAVAILABLE, thrown.getStatus());
            assertSame(signalCause, thrown);
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void offerAfterRejectionFailsWithSameCause() {
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        executor.rejecting = true;
        try {
            FormContentParser parser = parser(head, executor);
            Throwable cause = causeOf(offer(parser, "a=1"));
            assertSame(cause, causeOf(offer(parser, "&b=2")));
            assertEquals(1, executor.submissions, "已终结的解析不再提交排空任务");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void rejectionAfterIdleStillFailsParse() {
        // 排空任务已让出解码器后再次提交被拒：取内容方同样以失败收场，不等待不会运行的任务
        FullHttpRequest head = formHead();
        ManualExecutor executor = new ManualExecutor();
        try {
            FormContentParser parser = parser(head, executor);
            offer(parser, "a=1");
            executor.runPending();
            executor.rejecting = true;
            assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void eachParserKeepsItsOwnState() {
        FullHttpRequest first = formHead();
        FullHttpRequest second = formHead();
        try {
            FormContentParser firstParser = parser(first, INLINE);
            FormContentParser secondParser = parser(second, INLINE);
            offer(firstParser, "a=1");
            offer(secondParser, "a=2");
            assertNotSame(firstParser, secondParser);
            assertEquals(List.of("1"),
                    assertInstanceOf(FormRequestMessage.FormData.class, firstParser.parse().join()).formParams().get("a"));
            assertEquals(List.of("2"),
                    assertInstanceOf(FormRequestMessage.FormData.class, secondParser.parse().join()).formParams().get("a"));
        } finally {
            Requests.release(first);
            Requests.release(second);
        }
    }
}
