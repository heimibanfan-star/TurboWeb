package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.multipart.Attribute;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.handler.codec.http.multipart.FileUpload;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder.ErrorDataDecoderException;
import io.netty.handler.codec.http.multipart.InterfaceHttpData;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.BoundedMicroTaskExecutor;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.MultipartFile;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.testkit.Requests;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FormContentParser} 的严格核查：语义正确性、内存释放安全、凭据契约、
 * 并发安全与临界区竞态。以穷举切分点钉住流式解码语义，以反射探针钉住解码器销毁
 * 与上传数据体释放，以手动执行器与多线程竞态钉住收集状态锁的串行化不变式，
 * 以委托窗口与销毁竞态钉住销毁接口的幂等、凭据共用与资源必释放契约。
 */
class FormContentParserStrictTest {

    /** multipart 夹具：一个普通字段 k 与一个文件字段 doc。 */
    private static final String MULTIPART_BODY =
            "--T\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\nv\r\n"
                    + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"a.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\nhello\r\n--T--\r\n";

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

    /**
     * 延迟拒绝执行器：受理时只留存收尾回调，由用例在另一线程上统一以未受理收尾，
     * 用于构造拒绝回调与在队分块交付的竞态。
     */
    private static final class DeferredRejectExecutor implements MicroTaskExecutor {
        private final Deque<FinallyHandler> pending = new ArrayDeque<>();
        private int submissions;

        @Override
        public void submit(Runnable task, FinallyHandler finallyHandler) {
            submissions++;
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

    private static FormContentParser parser(FullHttpRequest head, MicroTaskExecutor executor) {
        return new FormContentParser(head, StandardCharsets.UTF_8, executor, DefaultHttpDataFactory.MINSIZE);
    }

    private static FormContentParser parser(FullHttpRequest head, MicroTaskExecutor executor, long minSize) {
        return new FormContentParser(head, StandardCharsets.UTF_8, executor, minSize);
    }

    private static FullHttpRequest formHead() {
        return Requests.postForm("/x", "");
    }

    private static FullHttpRequest multipartHead() {
        return Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T", "", StandardCharsets.UTF_8);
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

    /** 取消凭据探针：以取消原因落定的凭据，get 直接抛 CancellationException 而非包装为 ExecutionException。 */
    private static CancellationException cancellationOf(CompletableFuture<?> future) {
        return assertThrows(CancellationException.class, () -> future.get(5, TimeUnit.SECONDS));
    }

    /** 反射取解析器持有的解码器，用于钉住各路径的销毁事实。 */
    private static HttpPostRequestDecoder decoderOf(FormContentParser parser) {
        try {
            Field field = FormContentParser.class.getDeclaredField("decoder");
            field.setAccessible(true);
            return (HttpPostRequestDecoder) field.get(parser);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("decoder field probe failed", e);
        }
    }

    /** 反射取解析器的待喂队列：钉住终结路径清空残块，不滞留分块字节。 */
    private static Deque<?> queueOf(FormContentParser parser) {
        try {
            Field field = FormContentParser.class.getDeclaredField("queue");
            field.setAccessible(true);
            return (Deque<?>) field.get(parser);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("queue field probe failed", e);
        }
    }

    /** 反射取上传文件包装的 Netty 上传段，用于钉住驻留形态与数据体释放。 */
    private static FileUpload fileUploadOf(MultipartFile file) {
        try {
            Field field = FormRequestMessage.FormFile.class.getDeclaredField("fileUpload");
            field.setAccessible(true);
            return (FileUpload) field.get(file);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("fileUpload field probe failed", e);
        }
    }

    /** 解码器已销毁的探针：销毁后取字段列表被解码器拒绝。 */
    private static void assertDecoderDestroyed(HttpPostRequestDecoder decoder) {
        assertThrows(IllegalStateException.class, decoder::getBodyHttpDatas, "解码器应已销毁");
    }

    /**
     * 反射取多部分解码器的内部归档表：终止块喂入前 getBodyHttpDatas 被解码器拒绝，
     * 构造归档阶段失败须在收尾前触达已归档的字段。
     */
    @SuppressWarnings("unchecked")
    private static List<InterfaceHttpData> archivedDatasOf(HttpPostRequestDecoder decoder) {
        try {
            Field innerField = HttpPostRequestDecoder.class.getDeclaredField("decoder");
            innerField.setAccessible(true);
            Object inner = innerField.get(decoder);
            Field mapField = inner.getClass().getDeclaredField("bodyMapHttpData");
            mapField.setAccessible(true);
            Map<String, List<InterfaceHttpData>> map = (Map<String, List<InterfaceHttpData>>) mapField.get(inner);
            List<InterfaceHttpData> datas = new ArrayList<>();
            for (List<InterfaceHttpData> list : map.values()) {
                datas.addAll(list);
            }
            return datas;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("bodyMapHttpData field probe failed", e);
        }
    }

    /** 构造带一个文件段的 multipart 请求体，文件内容为给定字节。 */
    private static byte[] multipartBodyWithFile(String fieldName, String filename, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = ("--T\r\nContent-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        out.writeBytes(header);
        out.writeBytes(payload);
        out.writeBytes("\r\n--T--\r\n".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    @Nested
    class Semantics {

        @Test
        void plusAndPercentEscapesDecodeCorrectly() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "q=a+b%26c%3Dd&x=%25");
                FormRequestMessage.FormData content =
                        assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(List.of("a b&c=d"), content.formParams().get("q"), "加号解为空格，转义符解为字面字符");
                assertEquals(List.of("%"), content.formParams().get("x"));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void percentEscapeSplitAcrossChunksIsReassembled() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                // 张三 的 UTF-8 百分号编码在首个转义序列中途截断
                offer(parser, "n=%E5%");
                offer(parser, "BC%A0%E4%B8%89");
                FormRequestMessage.FormData content =
                        assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(List.of("张三"), content.formParams().get("n"), "跨分块的百分号转义完整重组");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void emptyAndMissingValuesArchiveAsEmptyStrings() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "a=&b&c=3");
                FormRequestMessage.FormData content =
                        assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(List.of(""), content.formParams().get("a"), "等号后无值归档为空串");
                assertEquals(List.of(""), content.formParams().get("b"), "无等号的键归档为空串");
                assertEquals(List.of("3"), content.formParams().get("c"));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void everySplitPointOfUrlencodedBodyParsesIdentically() {
            FullHttpRequest head = formHead();
            try {
                byte[] body = "a=1&bb=22&c=3".getBytes(StandardCharsets.UTF_8);
                for (int split = 0; split <= body.length; split++) {
                    FormContentParser parser = parser(head, INLINE);
                    offerBytes(parser, Arrays.copyOfRange(body, 0, split));
                    offerBytes(parser, Arrays.copyOfRange(body, split, body.length));
                    FormRequestMessage.FormData content =
                            assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                    assertEquals(List.of("1"), content.formParams().get("a"), "切分点 " + split);
                    assertEquals(List.of("22"), content.formParams().get("bb"), "切分点 " + split);
                    assertEquals(List.of("3"), content.formParams().get("c"), "切分点 " + split);
                }
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void everySplitPointOfMultipartBodyParsesIdentically() throws Exception {
            FullHttpRequest head = multipartHead();
            try {
                byte[] body = MULTIPART_BODY.getBytes(StandardCharsets.UTF_8);
                for (int split = 0; split <= body.length; split++) {
                    if (isCrlfSplitBeforeBoundary(body, split)) {
                        // 边界前 CRLF 被劈开的解码器语义边界由专门探针钉住，此处跳过
                        continue;
                    }
                    FormContentParser parser = parser(head, INLINE);
                    offerBytes(parser, Arrays.copyOfRange(body, 0, split));
                    offerBytes(parser, Arrays.copyOfRange(body, split, body.length));
                    FormRequestMessage.MultipartFormData content =
                            assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                    assertEquals(List.of("v"), content.formParams().get("k"), "切分点 " + split);
                    List<MultipartFile> docs = content.formFiles().get("doc");
                    assertEquals(1, docs.size(), "切分点 " + split);
                    assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), docs.getFirst().readAll(),
                            "切分点 " + split);
                    parser.destroy();
                }
            } finally {
                Requests.release(head);
            }
        }

        /**
         * 切分点是否恰好落在边界分隔符前的 CRLF 之间：首块以 CR 结尾、次块以 LF 加边界起始。
         * 该交错下解码器把 CR 并入数据，是 Netty 多部分解码器的语义边界。
         */
        private boolean isCrlfSplitBeforeBoundary(byte[] body, int split) {
            return split > 0 && split + 2 < body.length
                    && body[split - 1] == '\r' && body[split] == '\n'
                    && body[split + 1] == '-' && body[split + 2] == '-';
        }

        @Test
        void multipartCrlfSplitBeforeBoundaryLeaksCarriageReturn() throws Exception {
            // 钉住解码器语义边界：边界前 CRLF 跨块时 CR 并入该边界之前的数据段。
            // 切分点 51 落在字段 k 值后的 CRLF 之间，切分点 153 落在文件 doc 内容后的 CRLF 之间。
            // 若将来解码器修正，本用例应改为期望不含 CR 的正确值。
            FullHttpRequest head = multipartHead();
            try {
                byte[] body = MULTIPART_BODY.getBytes(StandardCharsets.UTF_8);
                int paramSplit = 51;
                int fileSplit = 153;
                assertTrue(isCrlfSplitBeforeBoundary(body, paramSplit), "切分点须落在边界前 CRLF 之间");
                assertTrue(isCrlfSplitBeforeBoundary(body, fileSplit), "切分点须落在边界前 CRLF 之间");

                FormContentParser atParam = parser(head, INLINE);
                offerBytes(atParam, Arrays.copyOfRange(body, 0, paramSplit));
                offerBytes(atParam, Arrays.copyOfRange(body, paramSplit, body.length));
                FormRequestMessage.MultipartFormData paramContent =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, atParam.parse().join());
                assertEquals(List.of("v\r"), paramContent.formParams().get("k"), "CR 被并入普通字段值");
                assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8),
                        paramContent.formFiles().get("doc").getFirst().readAll(), "后序完整文件段不受影响");
                atParam.destroy();

                FormContentParser atFile = parser(head, INLINE);
                offerBytes(atFile, Arrays.copyOfRange(body, 0, fileSplit));
                offerBytes(atFile, Arrays.copyOfRange(body, fileSplit, body.length));
                FormRequestMessage.MultipartFormData fileContent =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, atFile.parse().join());
                assertEquals(List.of("v"), fileContent.formParams().get("k"), "前序完整字段不受影响");
                assertArrayEquals("hello\r".getBytes(StandardCharsets.UTF_8),
                        fileContent.formFiles().get("doc").getFirst().readAll(), "CR 被并入文件内容");
                atFile.destroy();

                // 归因：同一交错直接喂裸解码器得到同样结果，确证边界源自解码器而非解析器喂入
                HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(
                        new DefaultHttpDataFactory(DefaultHttpDataFactory.MINSIZE), head, StandardCharsets.UTF_8);
                try {
                    offerRaw(decoder, Arrays.copyOfRange(body, 0, paramSplit));
                    offerRaw(decoder, Arrays.copyOfRange(body, paramSplit, body.length));
                    decoder.offer(LastHttpContent.EMPTY_LAST_CONTENT);
                    String raw = null;
                    for (InterfaceHttpData data : decoder.getBodyHttpDatas()) {
                        if (data instanceof Attribute attribute && "k".equals(attribute.getName())) {
                            raw = attribute.getValue();
                        }
                    }
                    assertEquals("v\r", raw, "裸解码器同样把 CR 并入值，边界属解码器自身");
                } finally {
                    decoder.destroy();
                }
            } finally {
                Requests.release(head);
            }
        }

        private void offerRaw(HttpPostRequestDecoder decoder, byte[] bytes) {
            DefaultHttpContent content = new DefaultHttpContent(Unpooled.wrappedBuffer(bytes));
            try {
                decoder.offer(content);
            } finally {
                content.release();
            }
        }

        @Test
        void multipartArchivesMultipleFilesUnderSameField() throws Exception {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "--T\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\nv\r\n"
                        + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"a.txt\"\r\n"
                        + "Content-Type: text/plain\r\n\r\nhello\r\n"
                        + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"b.txt\"\r\n"
                        + "Content-Type: text/plain\r\n\r\nworld\r\n"
                        + "--T\r\nContent-Disposition: form-data; name=\"z\"\r\n\r\n9\r\n"
                        + "--T--\r\n");
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                assertEquals(List.of("v"), content.formParams().get("k"));
                assertEquals(List.of("9"), content.formParams().get("z"));
                List<MultipartFile> docs = content.formFiles().get("doc");
                assertEquals(2, docs.size(), "同名文件段按出现顺序归档");
                assertEquals("a.txt", docs.get(0).filename());
                assertEquals("b.txt", docs.get(1).filename());
                assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), docs.get(0).readAll());
                assertArrayEquals("world".getBytes(StandardCharsets.UTF_8), docs.get(1).readAll());
                parser.destroy();
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void multipartBinaryFileContentIsPreservedByteForByte() throws Exception {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                byte[] payload = new byte[256];
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) i;
                }
                offerBytes(parser, multipartBodyWithFile("bin", "b.bin", payload));
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                MultipartFile file = content.formFiles().get("bin").getFirst();
                assertEquals(256, file.length());
                assertArrayEquals(payload, file.readAll(), "全字节域内容原样保真，不做文本归一");
                parser.destroy();
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void multipartWithoutFilesProducesEmptyFileArchive() {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "--T\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\nv\r\n--T--\r\n");
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                assertEquals(List.of("v"), content.formParams().get("k"));
                assertTrue(content.formFiles().isEmpty(), "无文件段时文件归档为空表");
                parser.destroy();
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void formFieldLimitIsEnforced() {
            FullHttpRequest head = formHead();
            try {
                StringBuilder atLimit = new StringBuilder();
                for (int i = 0; i < 128; i++) {
                    if (i > 0) {
                        atLimit.append('&');
                    }
                    atLimit.append('f').append(i).append("=v");
                }
                FormContentParser ok = parser(head, INLINE);
                offer(ok, atLimit.toString());
                assertEquals(128, assertInstanceOf(
                        FormRequestMessage.FormData.class, ok.parse().join()).formParams().size(),
                        "上限内的字段数全部归档");

                FormContentParser over = parser(head, INLINE);
                offer(over, atLimit + "&f128=v");
                assertTrue(over.parse().isCompletedExceptionally(), "超出字段数上限即拒绝");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void blankNameAttributeIsRejectedAtFeed() {
            // 钉住解码器边界：空名字段在喂入阶段即被解码器拒绝，到不了归档层
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                CompletableFuture<Void> signal = offer(parser, "=v&a=1");
                assertInstanceOf(ErrorDataDecoderException.class, causeOf(signal), "空名字段喂入即失败");
                assertSame(causeOf(signal), causeOf(parser.parse()), "内容凭据以同一失败原因落定");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void blankNameFileUploadIsRejectedAtFeed() {
            // 钉住解码器边界：空名文件段同样在喂入阶段被拒绝，不产出空键归档
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                CompletableFuture<Void> signal = offer(parser,
                        "--T\r\nContent-Disposition: form-data; name=\"\"; filename=\"a.txt\"\r\n"
                                + "Content-Type: text/plain\r\n\r\nhello\r\n--T--\r\n");
                assertInstanceOf(ErrorDataDecoderException.class, causeOf(signal), "空名文件段喂入即失败");
                assertSame(causeOf(signal), causeOf(parser.parse()), "内容凭据以同一失败原因落定");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void truncatedMultipartDropsIncompleteTrailingPart() {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                // 去掉收尾边界：解码器对缺失收尾宽容，未收齐的尾段被整段丢弃且不报错
                String truncated = MULTIPART_BODY.substring(0, MULTIPART_BODY.length() - "--T--\r\n".length());
                CompletableFuture<Void> signal = offer(parser, truncated);
                assertTrue(signal.isDone());
                assertFalse(signal.isCompletedExceptionally(), "未收齐的边界在喂入阶段不判错");
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                assertEquals(List.of("v"), content.formParams().get("k"), "前序完整段照常归档");
                assertNull(content.formFiles().get("doc"), "未收齐的尾段被静默丢弃，不产出半成品文件");
                parser.destroy();
            } finally {
                Requests.release(head);
            }
        }
    }

    @Nested
    class MemoryRelease {

        @Test
        void chunkUntouchedAfterFailure() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "n=%zz&a=1");
                ByteBuf chunk = Unpooled.wrappedBuffer("b=2".getBytes(StandardCharsets.UTF_8));
                try {
                    parser.offer(chunk);
                    assertEquals(1, chunk.refCnt(), "失败早退不 retain 分块");
                    assertEquals(0, chunk.readerIndex(), "失败早退不移动读指针");
                    assertEquals(3, chunk.readableBytes());
                } finally {
                    chunk.release();
                }
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void directChunkUntouchedAfterInputEnded() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "a=1");
                parser.parse().join();
                ByteBuf chunk = Unpooled.directBuffer(8);
                chunk.writeBytes("b=2".getBytes(StandardCharsets.UTF_8));
                try {
                    parser.offer(chunk);
                    assertEquals(1, chunk.refCnt(), "输入结束早退不 retain 直接内存分块");
                    assertEquals(0, chunk.readerIndex());
                    assertEquals(3, chunk.readableBytes());
                } finally {
                    chunk.release();
                }
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void chunkUntouchedAfterRejection() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            executor.rejecting = true;
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1");
                ByteBuf chunk = Unpooled.wrappedBuffer("b=2".getBytes(StandardCharsets.UTF_8));
                try {
                    parser.offer(chunk);
                    assertEquals(1, chunk.refCnt(), "拒绝后早退不 retain 分块");
                    assertEquals(0, chunk.readerIndex());
                    assertEquals(3, chunk.readableBytes());
                } finally {
                    chunk.release();
                }
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void directChunkUntouchedAfterDestroy() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "a=1");
                parser.destroy().join();
                ByteBuf chunk = Unpooled.directBuffer(8);
                chunk.writeBytes("b=2".getBytes(StandardCharsets.UTF_8));
                try {
                    parser.offer(chunk);
                    assertEquals(1, chunk.refCnt(), "销毁后早退不 retain 直接内存分块");
                    assertEquals(0, chunk.readerIndex(), "销毁后早退不移动读指针");
                    assertEquals(3, chunk.readableBytes());
                } finally {
                    chunk.release();
                }
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void offerCopiesBytesRatherThanHoldingReference() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                byte[] backing = "a=1".getBytes(StandardCharsets.UTF_8);
                ByteBuf chunk = Unpooled.wrappedBuffer(backing);
                try {
                    parser.offer(chunk);
                } finally {
                    chunk.release();
                }
                // 交付返回后改写共享底层数组：解析只依赖调用内拷出的字节
                Arrays.fill(backing, (byte) 'z');
                executor.open = true;
                executor.runPending();
                FormRequestMessage.FormData content =
                        assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(List.of("1"), content.formParams().get("a"), "offer 内拷贝，不持有交付方数组引用");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void diskResidentUploadTempFileIsDeletedOnDestroy() throws Exception {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE, 1);
                byte[] payload = "z".repeat(8192).getBytes(StandardCharsets.UTF_8);
                offerBytes(parser, multipartBodyWithFile("doc", "big.bin", payload));
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                FileUpload upload = fileUploadOf(content.formFiles().get("doc").getFirst());
                assertFalse(upload.isInMemory(), "阈值 1 字节使上传段转磁盘驻留");
                File temp = upload.getFile();
                assertTrue(temp.exists(), "磁盘驻留上传段持有临时文件");
                assertArrayEquals(payload, content.formFiles().get("doc").getFirst().readAll());

                parser.destroy().join();
                assertFalse(temp.exists(), "destroy 销毁解码器并删除磁盘临时文件");
                parser.destroy().join();
                assertFalse(temp.exists(), "重复 destroy 幂等，不重复销毁");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void inMemoryUploadBufferIsReleasedOnDestroy() throws Exception {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, MULTIPART_BODY);
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                ByteBuf buffer = fileUploadOf(content.formFiles().get("doc").getFirst()).getByteBuf();
                assertNotNull(buffer, "缺省阈值下小文件内存驻留");
                assertTrue(buffer.refCnt() > 0);
                parser.destroy().join();
                assertEquals(0, buffer.refCnt(), "destroy 释放内存驻留上传段的数据体");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void urlencodedDecoderIsDestroyedOnDestroy() {
            FullHttpRequest head = formHead();
            try {
                // 阈值 1 字节使长字段转磁盘驻留：归档后解码器仍由解析器持有，销毁时连带清掉临时数据
                FormContentParser parser = parser(head, INLINE, 1);
                offer(parser, "n=" + "y".repeat(8192));
                assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                HttpPostRequestDecoder decoder = decoderOf(parser);
                assertFalse(decoder.getBodyHttpDatas().isEmpty(), "归档后解码器仍存活，数据体由解析器持有");
                parser.destroy().join();
                assertDecoderDestroyed(decoder);
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void multipartDecoderStaysWithParserAndDestroyedOnDestroy() {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, MULTIPART_BODY);
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                HttpPostRequestDecoder decoder = decoderOf(parser);
                assertFalse(decoder.getBodyHttpDatas().isEmpty(), "归档后解码器仍由解析器持有，上传数据体可读");
                content.close();
                assertFalse(decoder.getBodyHttpDatas().isEmpty(), "纯视图内容 close 为空操作，不销毁解码器");
                parser.destroy().join();
                assertDecoderDestroyed(decoder);
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void feedFailureDestroysDecoderWithData() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE, 1);
                offer(parser, "n=" + "y".repeat(8192) + "&");
                offer(parser, "m=%zz&x=1");
                assertTrue(parser.parse().isCompletedExceptionally());
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void singleChunkFeedFailureDestroysDecoderWithData() {
            FullHttpRequest head = formHead();
            try {
                // 无效转义与长字段同块到达：喂入阶段即失败，已登记的磁盘驻留数据随解码器销毁
                FormContentParser parser = parser(head, INLINE, 1);
                offer(parser, "n=" + "y".repeat(8192) + "&m=%zz");
                assertTrue(parser.parse().isCompletedExceptionally());
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void rejectionDestroysDecoderWithData() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            executor.rejecting = true;
            try {
                FormContentParser parser = parser(head, executor, 1);
                offer(parser, "n=" + "y".repeat(8192));
                assertTrue(parser.parse().isCompletedExceptionally());
                assertDecoderDestroyed(decoderOf(parser));
                assertTrue(queueOf(parser).isEmpty(), "拒绝终结清空在队残块，不滞留分块字节");
            } finally {
                Requests.release(head);
            }
        }
    }

    @Nested
    class Contracts {

        @Test
        void chunkSignalsCompleteInOfferOrder() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                List<Integer> order = Collections.synchronizedList(new ArrayList<>());
                for (int i = 0; i < 5; i++) {
                    int index = i;
                    offer(parser, "k" + i + "=v&").whenComplete((ignored, error) -> order.add(index));
                }
                executor.open = true;
                executor.runPending();
                assertEquals(List.of(0, 1, 2, 3, 4), order, "消化凭据按交付顺序落定");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void lastChunkSignalCompletesBeforeContentSignal() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                List<String> order = Collections.synchronizedList(new ArrayList<>());
                offer(parser, "a=1").whenComplete((ignored, error) -> order.add("chunk"));
                parser.parse().whenComplete((ignored, error) -> order.add("content"));
                executor.open = true;
                executor.runPending();
                assertEquals(List.of("chunk", "content"), order, "末块消化先于内容落定，续订不越过收尾");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void lateOfferDuringPendingFinalizeIsIgnored() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1");
                CompletableFuture<Object> content = parser.parse();
                assertFalse(content.isDone(), "收尾任务尚未执行");

                CompletableFuture<Void> late = offer(parser, "&b=2");
                assertTrue(late.isDone(), "输入已标记结束，迟到分块凭据立即完成");
                assertFalse(late.isCompletedExceptionally());

                executor.open = true;
                executor.runPending();
                FormRequestMessage.FormData form =
                        assertInstanceOf(FormRequestMessage.FormData.class, content.join());
                assertEquals(List.of("1"), form.formParams().get("a"));
                assertNull(form.formParams().get("b"), "收尾未执行时到达的字节同样不归档");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void failureCauseIsSharedAcrossAllSignals() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                CompletableFuture<Void> bad = offer(parser, "n=%zz&a=1");
                CompletableFuture<Void> queued = offer(parser, "&b=2");
                executor.open = true;
                executor.runPending();
                CompletableFuture<Void> late = offer(parser, "&c=3");
                CompletableFuture<Object> content = parser.parse();

                Throwable cause = causeOf(bad);
                assertSame(cause, causeOf(queued), "在队残块以同一失败原因落定");
                assertSame(cause, causeOf(late), "失败后迟到分块以同一失败原因落定");
                assertSame(cause, causeOf(content), "内容凭据以同一失败原因落定，不额外包装");
                assertTrue(queueOf(parser).isEmpty(), "失败收尾清空在队残块，不滞留分块字节");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void parseFirstRejectionFailsContentSignal() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            executor.rejecting = true;
            try {
                FormContentParser parser = parser(head, executor);
                CompletableFuture<Object> content = parser.parse();
                assertTrue(content.isCompletedExceptionally(), "无分块交付时取内容被拒同样异常落定");
                RequestParseException cause = assertInstanceOf(RequestParseException.class, causeOf(content));
                assertEquals("form body parsing task is not accepted", cause.getMessage());
                assertEquals(StatusLine.SERVICE_UNAVAILABLE, cause.getStatus());
                assertSame(content, parser.parse(), "拒绝后重复取内容返回同一凭据");
                assertEquals(1, executor.submissions, "拒绝后不再提交排空任务");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void repeatedParseAfterFailureSharesOneSignalAndOneSubmission() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "n=%zz&a=1");
                CompletableFuture<Object> first = parser.parse();
                executor.open = true;
                executor.runPending();
                assertTrue(first.isCompletedExceptionally());
                assertSame(first, parser.parse(), "失败后重复取内容返回同一凭据");
                assertEquals(1, executor.submissions, "失败终结后不再提交排空任务");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void parseAfterCompletionReturnsSameInstance() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "a=1");
                CompletableFuture<Object> first = parser.parse();
                first.join();
                assertSame(first, parser.parse(), "落定后重复取内容仍返回同一凭据");
            } finally {
                Requests.release(head);
            }
        }
    }

    @Nested
    class Concurrency {

        @Test
        void concurrentOffersFromManyThreadsAllArchived() throws Exception {
            FullHttpRequest head = formHead();
            BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-strict-stress", 4, 64);
            try {
                FormContentParser parser = parser(head, offload);
                int threads = 8;
                int perThread = 16;
                CountDownLatch start = new CountDownLatch(1);
                List<CompletableFuture<Void>> signals = Collections.synchronizedList(new ArrayList<>());
                List<Thread> workers = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    int id = t;
                    workers.add(Thread.ofPlatform().start(() -> {
                        try {
                            start.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        for (int i = 0; i < perThread; i++) {
                            signals.add(offer(parser, "k" + id + "x" + i + "=v&"));
                        }
                    }));
                }
                start.countDown();
                for (Thread worker : workers) {
                    worker.join(10_000);
                    assertFalse(worker.isAlive(), "交付线程按时完成的");
                }
                for (CompletableFuture<Void> signal : signals) {
                    signal.get(10, TimeUnit.SECONDS);
                }
                assertEquals(threads * perThread, signals.size());
                FormRequestMessage.FormData content =
                        assertInstanceOf(FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(threads * perThread, content.formParams().size(), "并发交付的分块全部归档");
            } finally {
                Requests.release(head);
                offload.close();
            }
        }

        @Test
        void concurrentParseCallsShareOneSignalAndOneSubmission() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1");
                int callers = 16;
                CyclicBarrier barrier = new CyclicBarrier(callers);
                AtomicReferenceArray<CompletableFuture<Object>> results = new AtomicReferenceArray<>(callers);
                List<Thread> threads = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    int id = i;
                    threads.add(Thread.ofPlatform().start(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        results.set(id, parser.parse());
                    }));
                }
                for (Thread thread : threads) {
                    thread.join(10_000);
                    assertFalse(thread.isAlive());
                }
                CompletableFuture<Object> first = results.get(0);
                for (int i = 1; i < callers; i++) {
                    assertSame(first, results.get(i), "并发取内容返回同一凭据");
                }
                assertEquals(1, executor.submissions, "并发取内容只提交一个排空任务");
                executor.open = true;
                executor.runPending();
                Object content = first.get(5, TimeUnit.SECONDS);
                assertEquals(List.of("1"),
                        assertInstanceOf(FormRequestMessage.FormData.class, content).formParams().get("a"));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void concurrentOfferAndParseNeverHangOrLoseSignals() throws Exception {
            BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-strict-race", 2, 64);
            try {
                for (int round = 0; round < 100; round++) {
                    FullHttpRequest head = formHead();
                    try {
                        FormContentParser parser = parser(head, offload);
                        CyclicBarrier barrier = new CyclicBarrier(5);
                        List<CompletableFuture<Void>> signals = Collections.synchronizedList(new ArrayList<>());
                        AtomicReference<CompletableFuture<Object>> content = new AtomicReference<>();
                        List<Thread> threads = new ArrayList<>();
                        for (int t = 0; t < 4; t++) {
                            int id = t;
                            threads.add(Thread.ofPlatform().start(() -> {
                                try {
                                    barrier.await(5, TimeUnit.SECONDS);
                                } catch (Exception e) {
                                    throw new IllegalStateException(e);
                                }
                                for (int i = 0; i < 10; i++) {
                                    signals.add(offer(parser, "k" + id + "x" + i + "=v&"));
                                }
                            }));
                        }
                        threads.add(Thread.ofPlatform().start(() -> {
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            content.set(parser.parse());
                        }));
                        for (Thread thread : threads) {
                            thread.join(10_000);
                            assertFalse(thread.isAlive(), "第 " + round + " 轮竞态线程按时完成的");
                        }
                        for (CompletableFuture<Void> signal : signals) {
                            signal.get(10, TimeUnit.SECONDS);
                        }
                        assertEquals(40, signals.size(), "第 " + round + " 轮每个交付都有凭据");
                        Object parsed = content.get().get(10, TimeUnit.SECONDS);
                        assertTrue(assertInstanceOf(FormRequestMessage.FormData.class, parsed)
                                .formParams().size() <= 40, "输入结束后到达的分块不归档");
                    } finally {
                        Requests.release(head);
                    }
                }
            } finally {
                offload.close();
            }
        }

        @Test
        void offersAndParseOnVirtualThreadsCompleteWithoutPinning() throws Exception {
            FullHttpRequest head = formHead();
            BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-strict-vt", 2, 64);
            try {
                FormContentParser parser = parser(head, offload);
                List<Thread> deliverers = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    int id = t;
                    deliverers.add(Thread.ofVirtual().start(() -> {
                        for (int i = 0; i < 16; i++) {
                            offer(parser, "k" + id + "x" + i + "=v&");
                        }
                    }));
                }
                for (Thread deliverer : deliverers) {
                    deliverer.join(10_000);
                    assertFalse(deliverer.isAlive());
                }
                AtomicReference<Object> content = new AtomicReference<>();
                Thread caller = Thread.ofVirtual().start(() -> content.set(parser.parse().join()));
                caller.join(10_000);
                assertFalse(caller.isAlive(), "虚拟线程交付与取内容均按时完成的，等待锁不钉住载体线程");
                assertEquals(64, assertInstanceOf(
                        FormRequestMessage.FormData.class, content.get()).formParams().size());
            } finally {
                Requests.release(head);
                offload.close();
            }
        }

        @Test
        void yieldAndResubmitCyclesArchiveAllChunks() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                for (int i = 0; i < 10; i++) {
                    CompletableFuture<Void> signal = offer(parser, "k" + i + "=v&");
                    executor.runPending();
                    assertTrue(signal.isDone(), "每轮排空喂完在队分块后让出解码器");
                    assertFalse(signal.isCompletedExceptionally());
                }
                assertEquals(10, executor.submissions, "每次让出后的再交付都重新提交排空任务");
                executor.open = true;
                FormRequestMessage.FormData content = assertInstanceOf(
                        FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(10, content.formParams().size(), "让出与再提交循环不丢分块");
                assertEquals(11, executor.submissions, "收尾再提交一次");
            } finally {
                Requests.release(head);
            }
        }
    }

    @Nested
    class CriticalSectionRaces {

        @Test
        void duplicateNotAcceptCallbackIsHarmless() {
            FullHttpRequest head = formHead();
            // 执行器违约重复送达未受理回调：失败守卫使第二次收尾就地返回，不重复销毁
            MicroTaskExecutor doubleReject = (task, handler) -> {
                MicroTaskExecutor.FinallySignal signal = new MicroTaskExecutor.FinallySignal(
                        MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER, MicroTaskExecutor.FinallyType.NOT_ACCEPT);
                handler.onFinally(signal);
                handler.onFinally(signal);
            };
            try {
                FormContentParser parser = parser(head, doubleReject);
                CompletableFuture<Void> signal = offer(parser, "a=1");
                assertTrue(signal.isCompletedExceptionally());
                Throwable cause = causeOf(signal);
                assertSame(cause, causeOf(parser.parse()), "重复拒绝回调不改变已落定的失败原因");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void concurrentOffersAfterYieldSubmitExactlyOneDrain() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1&");
                executor.runPending();
                assertEquals(1, executor.submissions);

                CyclicBarrier barrier = new CyclicBarrier(2);
                Thread first = Thread.ofPlatform().start(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    offer(parser, "b=2&");
                });
                Thread second = Thread.ofPlatform().start(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    offer(parser, "c=3&");
                });
                first.join(10_000);
                second.join(10_000);
                assertFalse(first.isAlive());
                assertFalse(second.isAlive());
                assertEquals(2, executor.submissions, "让出后并发交付恰有一个提交排空任务");

                executor.open = true;
                executor.runPending();
                FormRequestMessage.FormData content = assertInstanceOf(
                        FormRequestMessage.FormData.class, parser.parse().join());
                assertEquals(List.of("1"), content.formParams().get("a"));
                assertEquals(List.of("2"), content.formParams().get("b"));
                assertEquals(List.of("3"), content.formParams().get("c"));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void failureRacingLateOffersConvergesToOneCause() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                CompletableFuture<Void> bad = offer(parser, "n=%zz&a=1");
                CompletableFuture<Void> queued = offer(parser, "&b=2");
                Thread drainer = Thread.ofPlatform().start(() -> {
                    executor.open = true;
                    executor.runPending();
                });
                List<CompletableFuture<Void>> late = new ArrayList<>();
                for (int i = 0; i < 1000 && !bad.isCompletedExceptionally(); i++) {
                    late.add(offer(parser, "&x=" + i));
                }
                drainer.join(10_000);
                assertFalse(drainer.isAlive());

                Throwable cause = causeOf(bad);
                assertSame(cause, causeOf(queued));
                for (CompletableFuture<Void> signal : late) {
                    assertTrue(signal.isDone(), "竞态中每个迟到交付都有落定凭据");
                    assertSame(cause, causeOf(signal), "失败前后到达的迟到分块收敛同一失败原因");
                }
                assertSame(cause, causeOf(parser.parse()));
                assertEquals(1, executor.submissions, "失败终结后不再提交排空任务");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void rejectionRacingQueuedOffersConvergesToOneCause() throws Exception {
            FullHttpRequest head = formHead();
            DeferredRejectExecutor executor = new DeferredRejectExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                List<CompletableFuture<Void>> signals = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    signals.add(offer(parser, "k" + i + "=v&"));
                }
                assertEquals(1, executor.submissions);

                CountDownLatch start = new CountDownLatch(1);
                Thread rejector = Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    executor.rejectAll();
                });
                start.countDown();
                for (int i = 5; i < 10; i++) {
                    signals.add(offer(parser, "k" + i + "=v&"));
                }
                rejector.join(10_000);
                assertFalse(rejector.isAlive());

                Throwable cause = causeOf(parser.parse());
                assertInstanceOf(RequestParseException.class, cause);
                for (CompletableFuture<Void> signal : signals) {
                    assertTrue(signal.isDone(), "拒绝竞态中每个交付都有落定凭据");
                    assertSame(cause, causeOf(signal), "拒绝前后到达的分块收敛同一失败原因");
                }
                assertDecoderDestroyed(decoderOf(parser));
                assertEquals(1, executor.submissions, "拒绝终结后不再提交排空任务");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void parseRacingDrainYieldSubmitsExactlyOnce() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1");
                executor.runPending();
                assertEquals(1, executor.submissions);

                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicReference<CompletableFuture<Object>> content = new AtomicReference<>();
                AtomicReference<CompletableFuture<Void>> late = new AtomicReference<>();
                Thread parserThread = Thread.ofPlatform().start(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    content.set(parser.parse());
                });
                Thread offerThread = Thread.ofPlatform().start(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    late.set(offer(parser, "&b=2"));
                });
                parserThread.join(10_000);
                offerThread.join(10_000);
                assertFalse(parserThread.isAlive());
                assertFalse(offerThread.isAlive());
                assertEquals(2, executor.submissions, "取内容与再交付竞态恰有一个提交排空任务");

                executor.open = true;
                executor.runPending();
                assertTrue(late.get().isDone(), "竞态中的交付凭据按时落定");
                FormRequestMessage.FormData form = assertInstanceOf(
                        FormRequestMessage.FormData.class, content.get().get(5, TimeUnit.SECONDS));
                assertEquals(List.of("1"), form.formParams().get("a"));
            } finally {
                Requests.release(head);
            }
        }
    }

    @Nested
    class Destroy {

        @Test
        void destroyIsIdempotentAndSharesOneCredential() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                CompletableFuture<Void> first = parser.destroy();
                assertTrue(first.isDone(), "无在飞任务时就地销毁，凭据同步落定");
                assertFalse(first.isCompletedExceptionally());
                assertSame(first, parser.destroy(), "重复销毁返回同一凭据");
                assertSame(first, parser.destroy(), "多次销毁仍共用一个凭据");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyWithoutInFlightTaskSelfCleans() {
            FullHttpRequest head = formHead();
            try {
                // INLINE 下交付即喂入并让出解码器：销毁时无在飞任务，就地清理
                FormContentParser parser = parser(head, INLINE);
                offer(parser, "a=1");
                CompletableFuture<Void> destroyed = parser.destroy();
                assertTrue(destroyed.isDone(), "无在飞排空任务，销毁就地完成");
                assertDecoderDestroyed(decoderOf(parser));
                assertInstanceOf(CancellationException.class, cancellationOf(parser.parse()),
                        "销毁后取内容以取消原因落定");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyBeforeParseCancelsContentAndLateOffers() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                parser.destroy().join();
                CompletableFuture<Object> content = parser.parse();
                CancellationException cause = cancellationOf(content);
                assertSame(content, parser.parse(), "销毁后重复取内容返回同一凭据");
                CompletableFuture<Void> late = offer(parser, "a=1");
                assertTrue(late.isCompletedExceptionally(), "销毁后到达的分块不再收集");
                assertSame(cause, cancellationOf(late), "销毁后迟到分块以同一取消原因落定");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyWithInFlightTaskDefersToDrainAndCancelsQueuedSignals() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                CompletableFuture<Void> first = offer(parser, "a=1&");
                CompletableFuture<Void> queued = offer(parser, "b=2");
                assertFalse(first.isDone(), "排空任务未放行，分块仍在队列中");

                CompletableFuture<Void> destroyed = parser.destroy();
                assertFalse(destroyed.isDone(), "有在飞任务时销毁委托该任务，凭据待其收尾后落定");
                assertEquals(1, executor.submissions, "销毁不另提交排空任务");

                executor.open = true;
                executor.runPending();

                assertTrue(destroyed.isDone(), "在飞任务观察到销毁请求后收尾，销毁凭据落定");
                CancellationException cause = cancellationOf(first);
                assertSame(cause, cancellationOf(queued), "在队残块以同一取消原因落定");
                assertSame(cause, cancellationOf(parser.parse()), "内容凭据以同一取消原因落定");
                assertDecoderDestroyed(decoderOf(parser));
                assertTrue(queueOf(parser).isEmpty(), "销毁收尾清空在队残块，不滞留分块字节");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyAfterSuccessReleasesDecoderAndInvalidatesView() throws Exception {
            FullHttpRequest head = multipartHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                offer(parser, MULTIPART_BODY);
                FormRequestMessage.MultipartFormData content =
                        assertInstanceOf(FormRequestMessage.MultipartFormData.class, parser.parse().join());
                ByteBuf buffer = fileUploadOf(content.formFiles().get("doc").getFirst()).getByteBuf();
                assertTrue(buffer.refCnt() > 0, "成功归档后上传数据体仍可读");

                parser.destroy().join();
                assertEquals(0, buffer.refCnt(), "销毁释放上传数据体，内容视图随之失效");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyAfterRejectionIsHarmless() {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            executor.rejecting = true;
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1");
                assertTrue(parser.parse().isCompletedExceptionally(), "拒绝路径已失败收口");
                assertDecoderDestroyed(decoderOf(parser));

                CompletableFuture<Void> destroyed = parser.destroy();
                assertTrue(destroyed.isDone(), "拒绝已销毁解码器，销毁凭据直接落定");
                assertSame(destroyed, parser.destroy(), "拒绝后重复销毁共用同一凭据");
                RequestParseException cause = assertInstanceOf(RequestParseException.class, causeOf(parser.parse()));
                assertEquals(StatusLine.SERVICE_UNAVAILABLE, cause.getStatus(), "销毁不改写已落定的拒绝原因");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyAfterFeedFailureKeepsFailureCause() {
            FullHttpRequest head = formHead();
            try {
                FormContentParser parser = parser(head, INLINE);
                CompletableFuture<Void> bad = offer(parser, "n=%zz&a=1");
                Throwable failureCause = causeOf(bad);
                CompletableFuture<Void> destroyed = parser.destroy();
                assertTrue(destroyed.isDone(), "失败已终结排空，销毁就地完成");
                assertFalse(destroyed.isCompletedExceptionally());
                assertSame(destroyed, parser.destroy(), "失败后重复销毁共用同一凭据");
                assertSame(failureCause, causeOf(parser.parse()), "销毁不改写已落定的失败原因");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyAfterArchiveFailureKeepsFailureCause() throws Exception {
            FullHttpRequest head = multipartHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                // 阈值 1 字节使字段转磁盘驻留：喂入完成后删掉临时文件，归档阶段读值失败
                FormContentParser parser = parser(head, executor, 1);
                offer(parser, "--T\r\nContent-Disposition: form-data; name=\"n\"\r\n\r\n"
                        + "y".repeat(8192) + "\r\n--T--\r\n");
                executor.open = true;
                executor.runPending();
                executor.open = false;
                for (InterfaceHttpData data : archivedDatasOf(decoderOf(parser))) {
                    if (data instanceof Attribute attribute) {
                        assertTrue(attribute.getFile().delete(), "删除磁盘驻留字段的临时文件以构造归档读值失败");
                    }
                }
                CompletableFuture<Object> content = parser.parse();
                // 收尾在另一线程执行：跨线程交接收集状态锁，收尾漏释放锁会使后续销毁死锁
                Thread finalizer = Thread.ofPlatform().start(executor::runPending);
                Throwable failureCause = causeOf(content);
                finalizer.join(10_000);
                assertFalse(finalizer.isAlive(), "收尾线程按时完成");
                assertInstanceOf(RequestParseException.class, failureCause, "归档读值失败以解析异常落定");

                AtomicReference<CompletableFuture<Void>> destroyedRef = new AtomicReference<>();
                Thread destroyer = Thread.ofPlatform().start(() -> destroyedRef.set(parser.destroy()));
                destroyer.join(10_000);
                assertFalse(destroyer.isAlive(), "跨线程销毁按时取得锁，收尾须已释放锁");
                CompletableFuture<Void> destroyed = destroyedRef.get();
                assertTrue(destroyed.isDone(), "归档失败已终结排空，销毁就地完成");
                assertSame(destroyed, parser.destroy(), "归档失败后重复销毁共用同一凭据");
                assertSame(failureCause, causeOf(parser.parse()), "销毁不改写已落定的归档失败原因");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void lateOfferAndRepeatedDestroyDuringDelegatedWindow() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                CompletableFuture<Void> first = offer(parser, "a=1&");
                CompletableFuture<Object> content = parser.parse();
                CompletableFuture<Void> destroyed = parser.destroy();
                assertFalse(destroyed.isDone(), "在飞任务未收尾，销毁凭据待其落定");
                assertSame(destroyed, parser.destroy(), "委托窗口内重复销毁共用同一凭据");
                assertFalse(destroyed.isDone(), "重复销毁不提前落定凭据");
                assertSame(content, parser.parse(), "委托窗口内取内容返回同一凭据");

                CompletableFuture<Void> late = offer(parser, "b=2");
                assertTrue(late.isCompletedExceptionally(), "销毁请求后迟到分块不再入队，立即异常落定");
                CancellationException cause = cancellationOf(late);
                assertEquals(1, executor.submissions, "销毁与迟到交付都不另提交排空任务");

                executor.open = true;
                executor.runPending();
                destroyed.get(5, TimeUnit.SECONDS);
                assertSame(cause, cancellationOf(first), "在队首块以同一取消原因落定");
                assertSame(cause, cancellationOf(content), "内容凭据以同一取消原因落定");
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyCredentialSettlesAfterResourcesAndSignals() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                CompletableFuture<Void> first = offer(parser, "a=1&");
                CompletableFuture<Void> queued = offer(parser, "b=2");
                CompletableFuture<Object> content = parser.parse();
                CompletableFuture<Void> destroyed = parser.destroy();
                assertFalse(destroyed.isDone());

                // 探针在销毁凭据落定的瞬间记录资源与在途凭据状态：落定即代表清理已全部完成
                HttpPostRequestDecoder decoder = decoderOf(parser);
                AtomicBoolean decoderDestroyedAtSettle = new AtomicBoolean();
                AtomicBoolean signalsSettledAtSettle = new AtomicBoolean();
                destroyed.whenComplete((ignored, error) -> {
                    signalsSettledAtSettle.set(first.isDone() && queued.isDone() && content.isDone());
                    try {
                        decoder.getBodyHttpDatas();
                        decoderDestroyedAtSettle.set(false);
                    } catch (IllegalStateException ex) {
                        decoderDestroyedAtSettle.set(true);
                    }
                });
                executor.open = true;
                executor.runPending();
                destroyed.get(5, TimeUnit.SECONDS);
                assertTrue(signalsSettledAtSettle.get(), "销毁凭据落定时在途凭据均已落定");
                assertTrue(decoderDestroyedAtSettle.get(), "销毁凭据落定时解码器已销毁");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void destroyDuringActiveDrainSettlesEveryCredential() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                List<CompletableFuture<Void>> signals = new ArrayList<>();
                for (int i = 0; i < 300; i++) {
                    signals.add(offer(parser, "k" + i + "=v&"));
                }
                Thread drainer = Thread.ofPlatform().start(() -> {
                    executor.open = true;
                    executor.runPending();
                });
                // 首块消化凭据落定即排空已在飞：此刻请求销毁，命中喂入中途的委托路径
                signals.getFirst().get(5, TimeUnit.SECONDS);
                CompletableFuture<Void> destroyed = parser.destroy();
                CompletableFuture<Object> content = parser.parse();
                drainer.join(10_000);
                assertFalse(drainer.isAlive(), "排空线程按时收尾");

                destroyed.get(5, TimeUnit.SECONDS);
                assertFalse(signals.getFirst().isCompletedExceptionally(), "销毁前已喂入的首块正常落定");
                for (CompletableFuture<Void> signal : signals) {
                    assertTrue(signal.isDone(), "喂入中途销毁后每个交付都有落定凭据");
                }
                cancellationOf(content);
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void rejectionFinalizesDelegatedDestroy() throws Exception {
            FullHttpRequest head = formHead();
            DeferredRejectExecutor executor = new DeferredRejectExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                List<CompletableFuture<Void>> signals = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    signals.add(offer(parser, "k" + i + "=v&"));
                }
                CompletableFuture<Void> destroyed = parser.destroy();
                assertFalse(destroyed.isDone(), "在飞任务未收尾，销毁委托等待");

                executor.rejectAll();
                destroyed.get(5, TimeUnit.SECONDS);
                Throwable cause = causeOf(parser.parse());
                assertInstanceOf(RequestParseException.class, cause, "拒绝先于销毁收尾落定时，内容以拒绝原因落定");
                for (CompletableFuture<Void> signal : signals) {
                    assertSame(cause, causeOf(signal), "在队分块以同一拒绝原因落定");
                }
                assertSame(destroyed, parser.destroy(), "拒绝收尾后重复销毁共用同一凭据");
                assertDecoderDestroyed(decoderOf(parser));
                assertEquals(1, executor.submissions, "拒绝终结后不再提交排空任务");
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void concurrentDestroyCallsShareOneCredential() throws Exception {
            FullHttpRequest head = formHead();
            ManualExecutor executor = new ManualExecutor();
            try {
                FormContentParser parser = parser(head, executor);
                offer(parser, "a=1");
                int callers = 16;
                CyclicBarrier barrier = new CyclicBarrier(callers);
                AtomicReferenceArray<CompletableFuture<Void>> results = new AtomicReferenceArray<>(callers);
                List<Thread> threads = new ArrayList<>();
                for (int i = 0; i < callers; i++) {
                    int id = i;
                    threads.add(Thread.ofPlatform().start(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        results.set(id, parser.destroy());
                    }));
                }
                for (Thread thread : threads) {
                    thread.join(10_000);
                    assertFalse(thread.isAlive());
                }
                CompletableFuture<Void> first = results.get(0);
                for (int i = 1; i < callers; i++) {
                    assertSame(first, results.get(i), "并发销毁返回同一凭据");
                }
                executor.open = true;
                executor.runPending();
                first.get(5, TimeUnit.SECONDS);
                assertDecoderDestroyed(decoderOf(parser));
            } finally {
                Requests.release(head);
            }
        }

        @Test
        void concurrentDestroyAndParseAlwaysReleasesDecoder() throws Exception {
            BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-strict-destroy", 2, 64);
            try {
                for (int round = 0; round < 100; round++) {
                    FullHttpRequest head = multipartHead();
                    try {
                        FormContentParser parser = parser(head, offload);
                        offer(parser, MULTIPART_BODY);
                        CyclicBarrier barrier = new CyclicBarrier(2);
                        AtomicReference<CompletableFuture<Object>> content = new AtomicReference<>();
                        AtomicReference<CompletableFuture<Void>> destroyed = new AtomicReference<>();
                        Thread parserThread = Thread.ofPlatform().start(() -> {
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            content.set(parser.parse());
                        });
                        Thread destroyThread = Thread.ofPlatform().start(() -> {
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            destroyed.set(parser.destroy());
                        });
                        parserThread.join(10_000);
                        destroyThread.join(10_000);
                        assertFalse(parserThread.isAlive(), "第 " + round + " 轮取内容线程按时完成");
                        assertFalse(destroyThread.isAlive(), "第 " + round + " 轮销毁线程按时完成");

                        // 销毁凭据必落定：无论与收尾如何交错，解码器最终都被销毁，不泄漏
                        destroyed.get().get(10, TimeUnit.SECONDS);
                        assertDecoderDestroyed(decoderOf(parser));
                        // 内容凭据必落定：或正常产出（销毁晚于归档），或以取消原因异常（销毁先于归档）
                        CompletableFuture<Object> parsed = content.get();
                        assertTrue(parsed.isDone(), "第 " + round + " 轮内容凭据已落定，不永等");
                    } finally {
                        Requests.release(head);
                    }
                }
            } finally {
                offload.close();
            }
        }

        @Test
        void destroyRacingOffersAndParseNeverHangs() throws Exception {
            BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-strict-destroy-offers", 2, 64);
            try {
                byte[] body = MULTIPART_BODY.getBytes(StandardCharsets.UTF_8);
                int third = body.length / 3;
                byte[][] slices = {
                        Arrays.copyOfRange(body, 0, third),
                        Arrays.copyOfRange(body, third, 2 * third),
                        Arrays.copyOfRange(body, 2 * third, body.length)
                };
                for (int round = 0; round < 100; round++) {
                    FullHttpRequest head = multipartHead();
                    try {
                        FormContentParser parser = parser(head, offload);
                        CyclicBarrier barrier = new CyclicBarrier(5);
                        List<CompletableFuture<Void>> signals = Collections.synchronizedList(new ArrayList<>());
                        AtomicReference<CompletableFuture<Object>> content = new AtomicReference<>();
                        AtomicReference<CompletableFuture<Void>> destroyed = new AtomicReference<>();
                        List<Thread> threads = new ArrayList<>();
                        for (int t = 0; t < 3; t++) {
                            int id = t;
                            threads.add(Thread.ofPlatform().start(() -> {
                                try {
                                    barrier.await(5, TimeUnit.SECONDS);
                                } catch (Exception e) {
                                    throw new IllegalStateException(e);
                                }
                                signals.add(offerBytes(parser, slices[id]));
                            }));
                        }
                        threads.add(Thread.ofPlatform().start(() -> {
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            content.set(parser.parse());
                        }));
                        threads.add(Thread.ofPlatform().start(() -> {
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            destroyed.set(parser.destroy());
                        }));
                        for (Thread thread : threads) {
                            thread.join(10_000);
                            assertFalse(thread.isAlive(), "第 " + round + " 轮竞态线程按时完成");
                        }
                        // 销毁凭据落定即全部清理完成：此后在途凭据必已经落定
                        destroyed.get().get(10, TimeUnit.SECONDS);
                        for (CompletableFuture<Void> signal : signals) {
                            assertTrue(signal.isDone(), "第 " + round + " 轮每个交付都有落定凭据");
                        }
                        assertTrue(content.get().isDone(), "第 " + round + " 轮内容凭据已落定，不永等");
                        assertDecoderDestroyed(decoderOf(parser));
                    } finally {
                        Requests.release(head);
                    }
                }
            } finally {
                offload.close();
            }
        }

        @Test
        void destroyRacingFeedFailureAlwaysSettles() throws Exception {
            BoundedMicroTaskExecutor offload = BoundedMicroTaskExecutor.of("form-strict-destroy-failure", 2, 64);
            try {
                for (int round = 0; round < 100; round++) {
                    FullHttpRequest head = formHead();
                    try {
                        FormContentParser parser = parser(head, offload);
                        // 喂入失败与销毁请求并发：无论谁先收尾，全部凭据必落定、解码器必销毁
                        CompletableFuture<Void> bad = offer(parser, "n=%zz&a=1");
                        CompletableFuture<Void> queued = offer(parser, "&b=2");
                        CompletableFuture<Void> destroyed = parser.destroy();
                        CompletableFuture<Object> content = parser.parse();
                        destroyed.get(10, TimeUnit.SECONDS);
                        assertTrue(bad.isDone(), "第 " + round + " 轮失败分块凭据已落定");
                        assertTrue(queued.isDone(), "第 " + round + " 轮在队分块凭据已落定");
                        assertTrue(content.isDone(), "第 " + round + " 轮内容凭据已落定");
                        assertDecoderDestroyed(decoderOf(parser));
                    } finally {
                        Requests.release(head);
                    }
                }
            } finally {
                offload.close();
            }
        }
    }
}