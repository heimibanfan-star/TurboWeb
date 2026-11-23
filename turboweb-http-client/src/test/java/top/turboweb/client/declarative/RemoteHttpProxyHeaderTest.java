package top.turboweb.client.declarative;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.core.HttpClientEngine;
import top.turboweb.client.core.StreamHandle;
import top.turboweb.client.core.StreamHandler;
import top.turboweb.client.declarative.encoder.JsonContentEncoder;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.uri.HttpAddress;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.serializer.JacksonJsonSerializer;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 远程代理请求头装配的用例：类型级、方法级与参数级三层按优先级覆盖，
 * 同层同名条目取值并入同一头，头名匹配不区分大小写。
 */
class RemoteHttpProxyHeaderTest {

    /**
     * 捕获引擎：记录最近一次收到的请求消息，返回固定响应，不发起真实传输。
     */
    private static final class CapturingEngine implements HttpClientEngine {

        HttpRequestMessage<byte[]> lastRequest;

        @Override
        public ByteResponseMessage request(HttpRequestMessage<byte[]> request) {
            this.lastRequest = request;
            return new ByteResponseMessage(StatusLine.OK, "ok".getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public StreamHandle stream(HttpRequestMessage<byte[]> request, StreamHandler handler) {
            throw new UnsupportedOperationException("捕获引擎不支持流式请求");
        }

        @Override
        public void close() {
        }
    }

    private CapturingEngine engine;

    /**
     * 以捕获引擎建立远程代理：默认编码器用 JSON 编码器，地址不参与真实传输。
     */
    private HeaderPriorityPort port() {
        engine = new CapturingEngine();
        JacksonJsonSerializer serializer = new JacksonJsonSerializer();
        RemoteHttpProxy proxy = RemoteHttpProxy.builder()
                .engine(engine)
                .jsonSerializer(serializer)
                .defaultAddresses(HttpAddress.addressOf("http://127.0.0.1"))
                .defaultContentEncoder(new JsonContentEncoder(serializer))
                .build();
        return new RemoteHttpProxyProcessor().process(HeaderPriorityPort.class, proxy);
    }

    @Test
    @DisplayName("参数级同名头覆盖方法级与类型级，未重名的低优先级头保留")
    void parameterHeaderOverridesClassAndMethodLevels() {
        HeaderPriorityPort port = port();

        port.detail("param", "p1", "p2");

        assertNotNull(engine.lastRequest);
        assertEquals(List.of("param"), engine.lastRequest.headers().values("X-Env"));
        assertEquals(List.of("m1"), engine.lastRequest.headers().values("X-Method"));
        assertEquals(List.of("c1", "c2"), engine.lastRequest.headers().values("X-Class"));
        assertEquals(List.of("p1", "p2"), engine.lastRequest.headers().values("X-Param"));
        assertEquals(List.of("s1", "s2"), engine.lastRequest.headers().values("X-Same"));
    }

    @Test
    @DisplayName("方法级空取值声明使低优先级同名头不带取值")
    void emptyMethodLevelDeclarationClearsClassHeader() {
        HeaderPriorityPort port = port();

        port.clear("param");

        assertNotNull(engine.lastRequest);
        assertFalse(engine.lastRequest.headers().contains("X-Class"));
        assertEquals(List.of("param"), engine.lastRequest.headers().values("X-Env"));
    }
}
