package top.turboweb.http.core.message;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link HttpRequestMessage} 的持有契约：构造期持有请求行与请求体内容，
 * 请求方式由请求行承接，头部读写由 {@link AbstractHttpMessage} 承载；
 * 无体消息 {@link VoidRequestMessage} 的内容恒为 {@code null}。
 */
class HttpRequestMessageTest {

    /** 不经内容通道的用例统一带入的标记内容 */
    private static final byte[] NO_CONTENT = new byte[0];

    private static HttpRequestMessage<byte[]> message() {
        return new HttpRequestMessage<>(
                new RequestLine(HttpRequestMethod.GET, new RequestTarget("/index?x=1")),
                NO_CONTENT);
    }

    @Test
    void carriesConstructorInjectedState() {
        RequestLine line = new RequestLine(HttpRequestMethod.POST, new RequestTarget("/x"));
        HttpRequestMessage<byte[]> message = new HttpRequestMessage<>(line, NO_CONTENT);

        assertEquals(HttpRequestMethod.POST, message.method(), "请求方式由请求行承接");
        assertSame(line, message.requestLine(), "请求行按入参原样持有");
        assertSame(NO_CONTENT, message.content(), "内容按入参原样持有");
    }

    @Test
    void headerChannelInheritedFromAbstractHttpMessage() {
        HttpRequestMessage<byte[]> message = message();
        message.headers().set("Content-Type", "application/json");
        message.headers().add("X-Multi", "a");
        message.headers().add("X-Multi", "b");

        assertEquals("application/json", message.headers().get("content-type"),
                "头读写在消息头实体上直接可用，头名查询大小写不敏感");
        assertEquals(List.of("a", "b"), message.headers().values("X-Multi"));
    }

    @Test
    void headerChannelIsReachableThroughHttpMessageView() {
        HttpRequestMessage<byte[]> message = message();
        message.headers().set("Content-Length", " 42 ");

        HttpMessage<RequestLine, byte[]> view = message;

        assertEquals(" 42 ", view.headers().get("Content-Length"), "头读取经 HttpMessage 视图可达");
        assertEquals(42L, view.headers().contentLength(), "Content-Length 兜底口径由 Headers 承载");
    }

    @Test
    void nullRequestLineIsRejected() {
        NullPointerException e = assertThrows(NullPointerException.class,
                () -> new HttpRequestMessage<>(null, NO_CONTENT));

        assertEquals("line must not be null", e.getMessage());
    }

    @Test
    void nullContentIsRejected() {
        NullPointerException e = assertThrows(NullPointerException.class,
                () -> new HttpRequestMessage<>(
                        new RequestLine(HttpRequestMethod.GET, new RequestTarget("/x")), null));

        assertEquals("content must not be null", e.getMessage());
    }

    @Test
    void voidMessageCarriesLineWithoutContent() {
        RequestLine line = new RequestLine(HttpRequestMethod.GET, new RequestTarget("/x"));
        VoidRequestMessage message = new VoidRequestMessage(line);

        assertSame(line, message.requestLine(), "无体消息请求行按入参原样持有");
        assertNull(message.content(), "无体消息内容恒为 null");
        assertEquals(HttpRequestMethod.GET, message.method(), "请求方式由请求行承接");
    }

    @Test
    void voidMessageNullRequestLineIsRejected() {
        NullPointerException e = assertThrows(NullPointerException.class,
                () -> new VoidRequestMessage(null));

        assertEquals("line must not be null", e.getMessage());
    }
}
