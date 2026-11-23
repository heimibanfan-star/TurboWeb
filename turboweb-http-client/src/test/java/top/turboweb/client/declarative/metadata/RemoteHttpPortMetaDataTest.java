package top.turboweb.client.declarative.metadata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.ByteRequestMessage;
import top.turboweb.http.core.HttpRequestMethod;
import top.turboweb.http.core.RequestLine;
import top.turboweb.http.core.RequestTarget;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 远程端口元数据的用例：定型属性建造期一次赋值，
 * message 经回调构建请求后填入定型公共头，外部后续修改不渗入。
 */
class RemoteHttpPortMetaDataTest {

    /**
     * 建立一条可作回调返回值的字节请求消息。
     */
    private static ByteRequestMessage newRequest() {
        return new ByteRequestMessage(
                new RequestLine(HttpRequestMethod.GET, new RequestTarget("http://example.com/order")),
                new byte[0]);
    }

    /**
     * 建立携带一条公共头的映射。
     */
    private static Map<String, String[]> commonHeaders() {
        Map<String, String[]> headers = new LinkedHashMap<>();
        headers.put("X-Trace-Id", new String[]{"a1", "a2"});
        return headers;
    }

    @Test
    @DisplayName("定型属性按构造值读出")
    void propertiesExposeConstructorValues() {
        RemoteHttpPortMetaData.RequestCallback callback = (args) -> null;
        RemoteHttpPortMetaData metaData = new RemoteHttpPortMetaData(
                "order/detail", commonHeaders(), HttpRequestMethod.POST, callback);

        assertEquals("order/detail", metaData.target());
        assertEquals(HttpRequestMethod.POST, metaData.method());
    }

    @Test
    @DisplayName("message 经回调构建请求后填入定型公共头并透传返回值")
    void messageFillsExtendHeadersAfterCallbackAndDelegates() {
        ByteRequestMessage request = newRequest();
        Object[] args = {"a", "b"};

        RemoteHttpPortMetaData metaData = new RemoteHttpPortMetaData(
                "order/detail", commonHeaders(), HttpRequestMethod.POST,
                cbArgs -> {
                    assertSame(args, cbArgs);
                    return request;
                });

        ByteRequestMessage returned = metaData.message(args);

        assertNotNull(returned);
        assertSame(request, returned);
        assertArrayEquals(new String[]{"a1", "a2"}, returned.headers().values("X-Trace-Id").toArray(),
                "定型公共头在回调返回后填入消息头，多值按定型顺序追加");
    }

    @Test
    @DisplayName("构造后源映射突变不渗入 message 填充的请求头")
    void messageHeadersIsolatedFromSourceMutations() {
        Map<String, String[]> source = commonHeaders();
        RemoteHttpPortMetaData metaData = new RemoteHttpPortMetaData(
                "order/detail", source, HttpRequestMethod.GET, args -> newRequest());

        source.put("X-Late", new String[]{"late"});
        source.get("X-Trace-Id")[0] = "mutated";

        ByteRequestMessage returned = metaData.message(new Object[0]);
        assertArrayEquals(new String[]{"a1", "a2"}, returned.headers().values("X-Trace-Id").toArray());
        assertFalse(returned.headers().contains("X-Late"));
    }

    @Test
    @DisplayName("回调设置的同名头被定型公共头覆盖")
    void commonHeadersOverrideCallbackSetHeaders() {
        RemoteHttpPortMetaData metaData = new RemoteHttpPortMetaData(
                "order/detail", commonHeaders(), HttpRequestMethod.GET,
                args -> {
                    ByteRequestMessage request = newRequest();
                    request.headers().set("X-Trace-Id", "b");
                    return request;
                });

        ByteRequestMessage returned = metaData.message(new Object[0]);
        assertArrayEquals(new String[]{"a1", "a2"}, returned.headers().values("X-Trace-Id").toArray(),
                "定型公共头整体覆盖回调设置的同名头");
    }

    @Test
    @DisplayName("回调返回 null 被拒绝")
    void nullCallbackResultIsRejected() {
        RemoteHttpPortMetaData metaData = new RemoteHttpPortMetaData(
                "order/detail", commonHeaders(), HttpRequestMethod.GET, args -> null);
        NullPointerException error = assertThrows(NullPointerException.class,
                () -> metaData.message(new Object[0]));
        assertEquals("callback result must not be null", error.getMessage());
    }
}
