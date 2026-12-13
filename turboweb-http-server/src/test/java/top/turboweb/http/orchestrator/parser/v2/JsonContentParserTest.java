package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.testkit.Requests;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JsonContentParser} 的基础口径：JSON 语义（trim、空体补 {}、花括号校验、
 * 跨分块拼接与多字节字符）、凭据契约（offer 即拷贝即落定、parse 不阻塞且幂等）、
 * 销毁契约（取消原因、委托在飞解码任务、幂等共用凭据）与卸载拒绝的失败收尾。
 */
class JsonContentParserTest {

    /** 就地执行器：提交即在调用线程执行，用于不关心线程归属的用例。 */
    private static final MicroTaskExecutor INLINE = (task, handler) -> {
        try {
            task.run();
        } finally {
            handler.onFinally(new MicroTaskExecutor.FinallySignal(
                    MicroTaskExecutor.FinallySignal.CallbackThread.WORKER, MicroTaskExecutor.FinallyType.EXECUTED));
        }
    };

    /** 拒绝执行器：提交即未受理，收尾在提交线程同步回调。 */
    private static final MicroTaskExecutor REJECTING = (task, handler) ->
            handler.onFinally(new MicroTaskExecutor.FinallySignal(
                    MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER, MicroTaskExecutor.FinallyType.NOT_ACCEPT));

    /** 手动执行器：提交只登记不执行，runPending 时在调用线程逐个执行并回调收尾。 */
    private static final class ManualExecutor implements MicroTaskExecutor {
        private final Deque<Runnable> pending = new ArrayDeque<>();
        private int submissions;

        @Override
        public void submit(Runnable task, FinallyHandler handler) {
            submissions++;
            pending.addLast(() -> {
                try {
                    task.run();
                } finally {
                    handler.onFinally(new MicroTaskExecutor.FinallySignal(
                            MicroTaskExecutor.FinallySignal.CallbackThread.WORKER,
                            MicroTaskExecutor.FinallyType.EXECUTED));
                }
            });
        }

        private void runPending() {
            while (!pending.isEmpty()) {
                pending.pollFirst().run();
            }
        }
    }

    private static JsonContentParser parserWith(MicroTaskExecutor executor) {
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            return new JsonContentParser(head, StandardCharsets.UTF_8, executor);
        } finally {
            Requests.release(head);
        }
    }

    private static void feed(HttpContentParser parser, byte[]... parts) {
        for (byte[] part : parts) {
            ByteBuf chunk = Unpooled.wrappedBuffer(part);
            try {
                parser.offer(chunk).join();
            } finally {
                chunk.release();
            }
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static Throwable causeOf(CompletableFuture<?> future) {
        try {
            future.join();
            return null;
        } catch (CompletionException ex) {
            return ex.getCause();
        } catch (CancellationException ex) {
            return ex;
        }
    }

    @Test
    void trimmedJsonObjectIsReturned() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("  {\"a\":1}  "));
        assertEquals("{\"a\":1}", parser.parse().join());
    }

    @Test
    void whitespaceOnlyBodyBecomesEmptyObject() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8(" \r\n\t "));
        assertEquals("{}", parser.parse().join());
    }

    @Test
    void emptyInputBecomesEmptyObject() {
        JsonContentParser parser = parserWith(INLINE);
        assertEquals("{}", parser.parse().join());
    }

    @Test
    void multiChunkBodyIsConcatenatedInOrder() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("{\"a\""), utf8(":1"), utf8("}"));
        assertEquals("{\"a\":1}", parser.parse().join());
    }

    @Test
    void multiByteCharacterAcrossChunkBoundarySurvives() {
        JsonContentParser parser = parserWith(INLINE);
        byte[] body = utf8("{\"n\":\"张三\"}");
        // 前缀 "{\"n\":\"" 占 6 字节，第 7 字节落在「张」的三字节序列中间
        feed(parser, Arrays.copyOfRange(body, 0, 7), Arrays.copyOfRange(body, 7, body.length));
        assertEquals("{\"n\":\"张三\"}", parser.parse().join());
    }

    @Test
    void headCharsetIsUsedForDecoding() {
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                "application/json; charset=GBK", "", StandardCharsets.UTF_8);
        try {
            JsonContentParser parser = new JsonContentParser(head, StandardCharsets.UTF_8, INLINE);
            feed(parser, "{\"n\":\"张三\"}".getBytes(Charset.forName("GBK")));
            assertEquals("{\"n\":\"张三\"}", parser.parse().join());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void defaultCharsetIsUsedWhenHeadOmitsCharset() {
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                "application/json", "", StandardCharsets.UTF_8);
        try {
            JsonContentParser parser = new JsonContentParser(head, Charset.forName("GBK"), INLINE);
            feed(parser, "{\"n\":\"张三\"}".getBytes(Charset.forName("GBK")));
            assertEquals("{\"n\":\"张三\"}", parser.parse().join(),
                    "头未声明 charset 时按装配期缺省字符集解码");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nonObjectBodyFailsWithBadRequest() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("[1,2]"));
        Throwable cause = causeOf(parser.parse());
        RequestParseException ex = assertInstanceOf(RequestParseException.class, cause);
        assertEquals("The request body is not a valid json", ex.getMessage());
        assertEquals(StatusLine.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void unclosedObjectFailsWithBadRequest() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("{\"a\":1"));
        assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
    }

    @Test
    void offerCopiesBytesAndCompletesImmediately() {
        JsonContentParser parser = parserWith(INLINE);
        ByteBuf chunk = Unpooled.wrappedBuffer(utf8("{\"a\":1}"));
        try {
            CompletableFuture<Void> signal = parser.offer(chunk);
            assertTrue(signal.isDone(), "拷贝完成即消化完毕，交付方可立即续订");
            assertEquals(1, chunk.refCnt(), "解析器不 retain 分块，释放归交付方");
        } finally {
            chunk.release();
        }
        assertEquals("{\"a\":1}", parser.parse().join(), "分块释放后内容仍完整，字节已在借用窗口内拷贝");
    }

    @Test
    void parseDoesNotBlockAndRepeatsShareCredential() {
        ManualExecutor executor = new ManualExecutor();
        JsonContentParser parser = parserWith(executor);
        feed(parser, utf8("{\"a\":1}"));
        CompletableFuture<Object> first = parser.parse();
        assertFalse(first.isDone(), "解码在卸载侧执行，parse 不阻塞等待");
        assertSame(first, parser.parse(), "重复取内容返回同一凭据");
        assertEquals(1, executor.submissions, "解码任务至多提交一次");
        executor.runPending();
        assertEquals("{\"a\":1}", first.join());
    }

    @Test
    void lateOfferAfterParseIsNotCollected() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("{\"a\":1}"));
        assertEquals("{\"a\":1}", parser.parse().join());
        ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
        try {
            CompletableFuture<Void> signal = parser.offer(late);
            assertTrue(signal.isDone());
            assertFalse(signal.isCompletedExceptionally(), "输入结束后到达的分块凭据立即正常完成");
        } finally {
            late.release();
        }
    }

    @Test
    void nullChunkIsRejected() {
        JsonContentParser parser = parserWith(INLINE);
        NullPointerException ex = assertThrows(NullPointerException.class, () -> parser.offer(null));
        assertEquals("chunk can not be null", ex.getMessage());
    }

    @Test
    void destroyBeforeParseCancelsContentAndLateOffer() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("{\"a\":1}"));
        assertTrue(parser.destroy().isDone(), "无在飞任务时就地销毁");
        CompletableFuture<Object> content = parser.parse();
        Throwable cause = causeOf(content);
        CancellationException cancel = assertInstanceOf(CancellationException.class, cause);
        assertEquals("json content parser destroyed", cancel.getMessage());
        assertSame(content, parser.parse(), "销毁后取内容返回同一已落定凭据");
        ByteBuf late = Unpooled.wrappedBuffer(utf8("x"));
        try {
            assertSame(cause, causeOf(parser.offer(late)), "销毁后交付的分块以同一取消原因落定");
        } finally {
            late.release();
        }
    }

    @Test
    void destroyIsIdempotentWithSharedSignal() {
        JsonContentParser parser = parserWith(INLINE);
        CompletableFuture<Void> first = parser.destroy();
        assertSame(first, parser.destroy());
        assertTrue(first.isDone());
    }

    @Test
    void destroyDuringDeferredDecodeDelegatesToTask() {
        ManualExecutor executor = new ManualExecutor();
        JsonContentParser parser = parserWith(executor);
        feed(parser, utf8("{\"a\":1}"));
        CompletableFuture<Object> content = parser.parse();
        CompletableFuture<Void> destroyed = parser.destroy();
        assertFalse(destroyed.isDone(), "有在飞解码任务时销毁委托该任务收尾");
        executor.runPending();
        assertTrue(destroyed.isDone(), "解码任务观察到销毁请求后落定销毁凭据");
        assertInstanceOf(CancellationException.class, causeOf(content));
    }

    @Test
    void destroyAfterSuccessKeepsContent() {
        JsonContentParser parser = parserWith(INLINE);
        feed(parser, utf8("{\"a\":1}"));
        CompletableFuture<Object> content = parser.parse();
        assertEquals("{\"a\":1}", content.join());
        assertTrue(parser.destroy().isDone());
        assertEquals("{\"a\":1}", content.join(), "已落定的字符串内容不因销毁改写");
    }

    @Test
    void rejectionFailsContentAndCompletesDestroySignal() {
        JsonContentParser parser = parserWith(REJECTING);
        feed(parser, utf8("{\"a\":1}"));
        CompletableFuture<Object> content = parser.parse();
        Throwable cause = causeOf(content);
        RequestParseException ex = assertInstanceOf(RequestParseException.class, cause);
        assertEquals("json body parsing task is not accepted", ex.getMessage());
        assertEquals(StatusLine.SERVICE_UNAVAILABLE, ex.getStatus());
        CompletableFuture<Void> destroyed = parser.destroy();
        assertTrue(destroyed.isDone(), "拒绝路径已就地清理，销毁凭据已落定");
        assertSame(destroyed, parser.destroy());
        assertSame(cause, causeOf(content), "销毁不改写拒绝原因");
    }
}