package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpContentParser} 的 SPI 缺省口径：无资源可释放的实现不覆写销毁接口时，
 * 缺省实现返回已完成的销毁凭据，调用方无需为实现是否持有资源而分支。
 */
class HttpContentParserTest {

    /** 最小实现：只覆写收取与取内容，销毁走 SPI 缺省实现。 */
    private static final HttpContentParser MINIMAL = new HttpContentParser() {
        @Override
        public CompletableFuture<Void> offer(ByteBuf chunk) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Object> parse() {
            return CompletableFuture.completedFuture(null);
        }
    };

    @Test
    void defaultDestroyReturnsCompletedCredential() {
        CompletableFuture<Void> destroyed = MINIMAL.destroy();

        assertNotNull(destroyed, "缺省销毁凭据不为 null");
        assertTrue(destroyed.isDone(), "无资源实现的缺省销毁即落定");
        assertFalse(destroyed.isCompletedExceptionally());
        assertNull(destroyed.join());
    }
}
