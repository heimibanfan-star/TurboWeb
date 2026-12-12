package top.turboweb.http.server.config;

import io.netty.handler.codec.http2.Http2Settings;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolNegotiator;
import io.netty.handler.ssl.SslContext;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSessionContext;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ServerConfig} 的默认值与建造者校验矩阵。
 * 校验是"链式方法立即抛出"的风格，因此每个非法参数都单独成例。
 */
class ServerConfigTest {

    @Test
    @DisplayName("默认值符合约定")
    void defaults() {
        ServerConfig config = ServerConfig.builder().build();

        assertEquals(10000, config.getMaxConnect());
        assertEquals(1, config.getIoThreadNum());
        assertNull(config.getSslContext(), "未配置ssl时上下文为null");
        assertEquals(1024 * 1024 * 10, config.getMaxContentLength());
        assertFalse(config.isEnableHttp2());
        assertEquals(60000L, config.getIdleCloseTime(), "缺省启用空闲回收60秒");
        assertEquals(1024 * 1024, config.getHighWatermark(), "缺省请求体队列高水位1MB");
        Http2Settings defaults = config.getHttp2Settings();
        assertNotNull(defaults);
        // 这批 getter 在 Netty 里混用 Long 与 int 返回；统一 (long) 转换后必然走
        // assertEquals(long, long)，避免 Integer-vs-Long 的装箱比较假红
        assertEquals(256L, (long) defaults.maxConcurrentStreams());
        assertEquals(1048576L, (long) defaults.initialWindowSize());
        assertEquals(16384L, (long) defaults.maxFrameSize());
        assertEquals(8192L, (long) defaults.maxHeaderListSize());
    }

    @Test
    @DisplayName("maxConnect 必须大于0")
    void maxConnectMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().maxConnect(0));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().maxConnect(-1));
    }

    @Test
    @DisplayName("ioThreadNum 必须大于0")
    void ioThreadNumMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().ioThreadNum(0));
    }

    @Test
    @DisplayName("maxContentLength 不得小于1024")
    void maxContentLengthFloor() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().maxContentLength(1023));
        assertDoesNotThrow(() -> ServerConfig.builder().maxContentLength(1024));
    }

    @Test
    @DisplayName("http2Settings 不能为null")
    void http2SettingsNotNull() {
        assertThrows(NullPointerException.class, () -> ServerConfig.builder().http2Settings(null));
    }

    @Test
    @DisplayName("idleCloseTime 被原样承载，0 合法而负数立即拒绝")
    void idleCloseTimeIsCarriedAndValidated() {
        assertEquals(30000L, ServerConfig.builder().idleCloseTime(30000).build().getIdleCloseTime());
        assertEquals(0L, ServerConfig.builder().idleCloseTime(0).build().getIdleCloseTime(),
                "0 表示不启用空闲回收，是合法取值");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().idleCloseTime(-1),
                "负数阈值必须立即抛出");
    }

    @Test
    @DisplayName("highWatermark 被原样承载，1 合法而非正数立即拒绝")
    void highWatermarkIsCarriedAndValidated() {
        assertEquals(4096, ServerConfig.builder().highWatermark(4096).build().getHighWatermark());
        assertEquals(1, ServerConfig.builder().highWatermark(1).build().getHighWatermark(),
                "1 是合法的最小高水位");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().highWatermark(0),
                "高水位为0意味着任何分块都停读，必须立即抛出");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().highWatermark(-1));
    }

    @Test
    @DisplayName("sslContext 被原样承载（引用相同）")
    void sslContextIsCarriedByReference() {
        SslContext fake = new NoTlsSslContext();
        ServerConfig config = ServerConfig.builder().sslContext(fake).build();
        assertSame(fake, config.getSslContext(), "非 null 上下文必须原样带出，不能被 setter 吞掉");
    }

    /**
     * 夹具：不触碰任何 TLS provider、不读信任库、不建 SSLEngine 的 {@link SslContext} 占位实现。
     * 仅用于把非 null 引用喂给 {@code ServerConfig.Builder.sslContext}，以满足 spec §2.2
     * "不引入 TLS 夹具"——它不建立任何真实 SSL 上下文，所有抽象方法返回 null / 空。
     */
    @SuppressWarnings("deprecation") // Netty 4.2 的 ApplicationProtocolNegotiator 已过时，但仍是抽象方法
    private static final class NoTlsSslContext extends SslContext {

        @Override
        public boolean isClient() {
            return true;
        }

        @Override
        public List<String> cipherSuites() {
            return List.of();
        }

        @Override
        public ApplicationProtocolNegotiator applicationProtocolNegotiator() {
            return null;
        }

        @Override
        public SSLEngine newEngine(ByteBufAllocator alloc) {
            return null;
        }

        @Override
        public SSLEngine newEngine(ByteBufAllocator alloc, String peerHost, int peerPort) {
            return null;
        }

        @Override
        public SSLSessionContext sessionContext() {
            return null;
        }
    }

    @Test
    @DisplayName("合法参数被原样承载")
    void validValuesAreCarried() {
        Http2Settings settings = new Http2Settings().maxConcurrentStreams(8);
        ServerConfig config = ServerConfig.builder()
                .maxConnect(10)
                .ioThreadNum(2)
                .maxContentLength(2048)
                .enableHttp2(true)
                .http2Settings(settings)
                .build();

        assertEquals(10, config.getMaxConnect());
        assertEquals(2, config.getIoThreadNum());
        assertEquals(2048, config.getMaxContentLength());
        assertTrue(config.isEnableHttp2());
        assertSame(settings, config.getHttp2Settings());
    }
}
