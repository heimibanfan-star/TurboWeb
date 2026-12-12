package top.turboweb.http.orchestrator.parser;

import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.testkit.Carriers;
import top.turboweb.http.testkit.Requests;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link JsonContentParser} 的 JSON 请求体解析：Content-Type 校验、空体补默认对象、
 * 花括号口径与解码字符集的头声明优先回落缺省。
 */
class JsonContentParserTest {

    private final JsonContentParser parser = new JsonContentParser();

    @Test
    void nullRequestIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> parser.parse(null, Flux.empty(), StandardCharsets.UTF_8));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void nullBodyIsRejected() {
        FullHttpRequest req = Requests.postJson("/x", "{}");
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
        FullHttpRequest req = Requests.postJson("/x", "{}");
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), null));
            assertEquals("defaultCharset can not be null", ex.getMessage());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void jsonBodyIsParsedToString() {
        FullHttpRequest req = Requests.postJson("/x", "{\"a\":1}");
        try {
            assertEquals("{\"a\":1}", parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void surroundingWhitespaceIsTrimmed() {
        FullHttpRequest req = Requests.postJson("/x", "  {\"a\":1}  ");
        try {
            assertEquals("{\"a\":1}", parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void blankBodyBecomesEmptyObject() {
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", Requests.JSON_CONTENT_TYPE, "   ",
                StandardCharsets.UTF_8);
        try {
            assertEquals("{}", parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void nonJsonContentTypeIsRejected() {
        FullHttpRequest form = Requests.postForm("/x", "a=1");
        try {
            RequestParseException ex = assertThrows(RequestParseException.class,
                    () -> parser.parse(form, Carriers.bodyOf(form), StandardCharsets.UTF_8));
            assertEquals("contentType is not application/json", ex.getMessage());
            assertEquals(StatusLine.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
        } finally {
            Requests.release(form);
        }
    }

    @Test
    void missingContentTypeIsRejected() {
        FullHttpRequest req = Requests.get("/x");
        try {
            RequestParseException ex = assertThrows(RequestParseException.class,
                    () -> parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
            assertEquals("contentType is not application/json", ex.getMessage());
            assertEquals(StatusLine.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void bodyNotWrappedInObjectBracesIsRejected() {
        FullHttpRequest plain = Requests.postJson("/x", "not-a-json");
        FullHttpRequest array = Requests.postJson("/x", "[1,2]");
        try {
            RequestParseException ex = assertThrows(RequestParseException.class,
                    () -> parser.parse(plain, Carriers.bodyOf(plain), StandardCharsets.UTF_8));
            assertEquals("The request body is not a valid json", ex.getMessage());
            assertEquals(StatusLine.BAD_REQUEST, ex.getStatus());
            assertThrows(RequestParseException.class,
                    () -> parser.parse(array, Carriers.bodyOf(array), StandardCharsets.UTF_8),
                    "数组体不在对象花括号口径内，同样拒绝");
        } finally {
            Requests.release(plain);
            Requests.release(array);
        }
    }

    @Test
    void jsonCharsetComesFromContentTypeHeader() {
        // 体字节按 GBK 写入，头声明 charset=GBK，缺省字符集给 UTF-8：取值须按头声明解码
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "application/json; charset=GBK",
                "{\"n\":\"张三\"}", Charset.forName("GBK"));
        try {
            assertEquals("{\"n\":\"张三\"}", parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void jsonCharsetFallsBackToGivenDefaultWhenHeaderOmitsIt() {
        // 头不带 charset 段：体字节按 GBK 写入，缺省字符集给 GBK，取值须按缺省解码
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "application/json",
                "{\"n\":\"张三\"}", Charset.forName("GBK"));
        try {
            assertEquals("{\"n\":\"张三\"}",
                    parser.parse(req, Carriers.bodyOf(req), Charset.forName("GBK")));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void parsedStringSurvivesAfterRequestRelease() {
        // 解析期已完成字节到字符串的复制，请求对象随即可被调用方释放
        FullHttpRequest req = Requests.postJson("/x", "{\"a\":1}");
        String jsonString = (String) parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8);
        Requests.release(req);
        assertEquals("{\"a\":1}", jsonString);
    }

    @Test
    void multiByteCharacterSplitAcrossChunksIsDecodedWhole() {
        // 请求体取尽后一次解码：切点落在多字节字符内部也不截断
        // 请求头只取夹具的头域，其自带的体不参与交付
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            byte[] json = "{\"n\":\"张三\"}".getBytes(StandardCharsets.UTF_8);
            // 前缀 {"n":" 占 6 字节，张 占 3 字节：切在第 7 字节即落在 张 的编码内部
            byte[] first = Arrays.copyOfRange(json, 0, 7);
            byte[] second = Arrays.copyOfRange(json, 7, json.length);
            assertEquals("{\"n\":\"张三\"}",
                    parser.parse(head, Carriers.bodyOfChunks(head, first, second), StandardCharsets.UTF_8));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void parseReturnsTheStringItself() {
        FullHttpRequest req = Requests.postJson("/x", "{\"a\":1}");
        try {
            Object content = parser.parse(req, Carriers.bodyOf(req), StandardCharsets.UTF_8);
            assertSame(String.class, content.getClass(), "JSON 解析产出即字符串本身，无包装内容类");
        } finally {
            Requests.release(req);
        }
    }
}
