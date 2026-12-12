package top.turboweb.http.orchestrator.parser;

import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import top.turboweb.http.core.MultipartFile;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.testkit.Carriers;
import top.turboweb.http.testkit.Requests;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FormContentParser} 的表单请求体解析：Content-Type 校验、字段与文件归档、
 * 解码字符集的头声明优先回落缺省，以及 urlencoded 与 multipart 的产出类型分野与释放归属。
 */
class FormContentParserTest {

    /** multipart 夹具：一个普通字段 k 与一个文件字段 doc。 */
    private static final String MULTIPART_BODY =
            "--T\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\nv\r\n"
                    + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"a.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\nhello\r\n--T--\r\n";

    private final FormContentParser parser = new FormContentParser();

    private static FullHttpRequest multipart() {
        return Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T",
                MULTIPART_BODY, StandardCharsets.UTF_8);
    }

    @Test
    void nullRequestIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> parser.parse(null, Flux.empty(), StandardCharsets.UTF_8));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void nullBodyIsRejected() {
        FullHttpRequest req = Requests.postForm("/x", "a=1");
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> parser.parse(req, null, StandardCharsets.UTF_8));
            assertEquals("body can not be null", ex.getMessage());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void nullDefaultCharsetIsRejected() {
        FullHttpRequest req = Requests.postForm("/x", "a=1");
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), null));
            assertEquals("defaultCharset can not be null", ex.getMessage());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void urlencodedBodyIsParsedToPlainFormData() {
        FullHttpRequest req = Requests.postForm("/x", "name=alice&age=30&tag=a&tag=b");
        try {
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            Map<String, List<String>> params = content.formParams();
            assertEquals(List.of("alice"), params.get("name"));
            assertEquals(List.of("30"), params.get("age"));
            assertEquals(List.of("a", "b"), params.get("tag"));
            assertFalse(content instanceof FormRequestMessage.MultipartFormData,
                    "urlencoded 请求不产出多部分内容");
            assertFalse(content instanceof AutoCloseable, "普通表单字段为堆上字符串，不背负关闭义务");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipartBodyIsParsedToMultipartFormData() {
        FullHttpRequest req = multipart();
        try {
            FormRequestMessage.MultipartFormData content = assertInstanceOf(
                    FormRequestMessage.MultipartFormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            assertEquals(List.of("v"), content.formParams().get("k"));
            List<MultipartFile> docs = content.formFiles().get("doc");
            assertEquals(1, docs.size(), "multipart 文件段归档进 formFiles");
            assertEquals("a.txt", docs.getFirst().filename());
            content.close();
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void nonFormContentTypeIsRejected() {
        FullHttpRequest json = Requests.postJson("/x", "{}");
        FullHttpRequest none = Requests.get("/x");
        try {
            RequestParseException ex = assertThrows(RequestParseException.class,
                    () -> parser.parse(json, Carriers.bodyOf(json), StandardCharsets.UTF_8));
            assertEquals("contentType is not application/x-www-form-urlencoded or multipart/form-data", ex.getMessage());
            assertEquals(StatusLine.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
            assertThrows(RequestParseException.class,
                    () -> parser.parse(none, Carriers.bodyOf(none), StandardCharsets.UTF_8));
        } finally {
            Requests.release(json);
            Requests.release(none);
        }
    }

    @Test
    void formCharsetComesFromContentTypeHeader() {
        // 张三 的 GBK 百分号编码：%D5%C5 为张、%C8%FD 为三
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x",
                "application/x-www-form-urlencoded; charset=GBK", "n=%D5%C5%C8%FD", StandardCharsets.UTF_8);
        try {
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            assertEquals(List.of("张三"), content.formParams().get("n"), "解码按头声明的字符集，不受缺省字符集影响");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void formCharsetFallsBackToGivenDefaultWhenHeaderOmitsIt() {
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x",
                "application/x-www-form-urlencoded", "n=%D5%C5%C8%FD", StandardCharsets.UTF_8);
        try {
            FormRequestMessage.FormData content = assertInstanceOf(FormRequestMessage.FormData.class,
                    parser.parse(req, Carriers.bodyOf(req), Charset.forName("GBK")));
            assertEquals(List.of("张三"), content.formParams().get("n"), "头不带 charset 段时回落到传入的缺省字符集");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void parsedMapsAreStableAcrossCalls() {
        FullHttpRequest req = Requests.postForm("/x", "a=1");
        try {
            FormRequestMessage.FormData content =
                    assertInstanceOf(FormRequestMessage.FormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            assertSame(content.formParams(), content.formParams(), "解析结果一次成型，多次访问返回同一 Map");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void parsedDataAvailableAfterRequestRelease() {
        // 解析期请求体数据已归档为内容对象的持有物，请求对象可先于属性访问释放
        FullHttpRequest req = Requests.postForm("/x", "a=1");
        FormRequestMessage.FormData content =
                assertInstanceOf(FormRequestMessage.FormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        Requests.release(req);
        assertEquals(List.of("1"), content.formParams().get("a"));
    }

    @Test
    void multipartDataAvailableAfterRequestRelease() {
        // 解析期请求体字节已转入解码器持有的数据对象，请求对象可先于文件读取释放
        FullHttpRequest req = multipart();
        FormRequestMessage.MultipartFormData content = assertInstanceOf(
                FormRequestMessage.MultipartFormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        Requests.release(req);
        assertEquals(1, content.formFiles().get("doc").size());
        content.close();
    }

    @Test
    void malformedUrlencodedBodyPropagatesDecoderFailure() {
        // %zz 非合法百分号编码，分块喂入解码器时解码失败；钉住口径：异常原样传播
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x",
                "application/x-www-form-urlencoded", "n=%zz", StandardCharsets.UTF_8);
        try {
            assertThrows(HttpPostRequestDecoder.ErrorDataDecoderException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipartCloseIsIdempotent() {
        FullHttpRequest req = multipart();
        try {
            FormRequestMessage.MultipartFormData content = assertInstanceOf(
                    FormRequestMessage.MultipartFormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            content.close();
            assertDoesNotThrow(content::close, "二次 close 不再触发解码器销毁");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipartBlankFieldNamePropagatesDecoderFailure() {
        // 段名字为空白：分块喂入解码器时即拒绝，异常经销毁分支原样传播
        String body = "--T\r\nContent-Disposition: form-data; name=\" \"\r\n\r\nv\r\n--T--\r\n";
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T",
                body, StandardCharsets.UTF_8);
        try {
            assertThrows(HttpPostRequestDecoder.ErrorDataDecoderException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipartDecoderConstructionFailurePropagates() {
        // boundary 段附带的 charset 名非法：解码器构造期即拒绝，此时解码器尚未建成，
        // 残留数据由工厂清理分支收尾，异常原样传播
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/up",
                "multipart/form-data; boundary=T; charset=bad name!", MULTIPART_BODY, StandardCharsets.UTF_8);
        try {
            assertThrows(HttpPostRequestDecoder.ErrorDataDecoderException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void blankFileFieldNameIsRejectedByDecoder() {
        // 文件段名字为空白同样在分块喂入时拒绝，不进入归档
        String body = "--T\r\nContent-Disposition: form-data; name=\" \"; filename=\"a.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nhello\r\n--T--\r\n";
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T",
                body, StandardCharsets.UTF_8);
        try {
            assertThrows(HttpPostRequestDecoder.ErrorDataDecoderException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipartWithoutBoundaryDoesNotThrow() {
        // 头声明 multipart 但未给 boundary：Netty 回落按普通表单解码，不报错，产出类型仍按头 MIME 判定
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/up", "multipart/form-data",
                MULTIPART_BODY, StandardCharsets.UTF_8);
        try {
            FormRequestMessage.MultipartFormData content = assertInstanceOf(
                    FormRequestMessage.MultipartFormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            content.close();
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipleFilesUnderSameNameAccumulate() {
        String body = "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"a.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nhello\r\n"
                + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"b.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\nworld\r\n--T--\r\n";
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T",
                body, StandardCharsets.UTF_8);
        try {
            FormRequestMessage.MultipartFormData content = assertInstanceOf(
                    FormRequestMessage.MultipartFormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            List<MultipartFile> docs = content.formFiles().get("doc");
            assertEquals(2, docs.size(), "同名文件段按到达顺序累积进同一列表");
            assertEquals("a.txt", docs.get(0).filename());
            assertEquals("b.txt", docs.get(1).filename());
            content.close();
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void longFieldSpanningChunksIsAccepted() {
        // 单字段跨多个分块累积：解码器的字段缓冲上限取关闭值，长字段不被判为超长
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            String value = "x".repeat(4096);
            byte[] body = ("n=" + value).getBytes(StandardCharsets.UTF_8);
            byte[] first = Arrays.copyOfRange(body, 0, 1500);
            byte[] second = Arrays.copyOfRange(body, 1500, 3000);
            byte[] third = Arrays.copyOfRange(body, 3000, body.length);
            FormRequestMessage.FormData content = assertInstanceOf(FormRequestMessage.FormData.class,
                    parser.parse(head, Carriers.bodyOfChunks(head, first, second, third), StandardCharsets.UTF_8));
            assertEquals(List.of(value), content.formParams().get("n"), "跨分块的长字段完整归档");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void multipartBoundarySplitAcrossChunksIsParsed() {
        // 切点落在边界定界符内部：增量解码按字节累积识别边界，不因分块边界漏段
        FullHttpRequest head = multipart();
        try {
            byte[] body = MULTIPART_BODY.getBytes(StandardCharsets.UTF_8);
            byte[] first = Arrays.copyOfRange(body, 0, 2);
            byte[] second = Arrays.copyOfRange(body, 2, 60);
            byte[] third = Arrays.copyOfRange(body, 60, body.length);
            FormRequestMessage.MultipartFormData content = assertInstanceOf(
                    FormRequestMessage.MultipartFormData.class,
                    parser.parse(head, Carriers.bodyOfChunks(head, first, second, third), StandardCharsets.UTF_8));
            assertEquals(List.of("v"), content.formParams().get("k"));
            List<MultipartFile> docs = content.formFiles().get("doc");
            assertEquals(1, docs.size(), "边界跨分块仍只识别出一个文件段");
            assertEquals("a.txt", docs.getFirst().filename());
            content.close();
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void headCarryingBodyIsNotDecodedTwice() {
        // 整块请求作为请求头到达时其自带请求体：解码器只收头视图，构造期不解码，
        // 请求体只经逐块喂入解码一遍，字段不重复归档
        FullHttpRequest req = Requests.postForm("/x", "a=1&a=2");
        try {
            FormRequestMessage.FormData content = assertInstanceOf(FormRequestMessage.FormData.class,
                    parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            assertEquals(List.of("1", "2"), content.formParams().get("a"), "同名字段只按请求体出现次数归档");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void fileBytesReadableAfterRequestRelease() throws IOException {
        // 解析期文件字节已转入解码器持有的数据对象，请求释放后仍可按读取契约取全部内容
        FullHttpRequest req = multipart();
        FormRequestMessage.MultipartFormData content = assertInstanceOf(
                FormRequestMessage.MultipartFormData.class, parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        Requests.release(req);
        MultipartFile doc = content.formFiles().get("doc").getFirst();
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), doc.readAll());
        assertEquals(5, doc.length());
        assertEquals("text/plain", doc.contentType());
        content.close();
    }
}
