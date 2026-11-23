package top.turboweb.client.rest.options;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 携带 JSON 请求体的请求选项用例：请求体经构造器定型、编码可经方法改写，
 * 缺省编码为 UTF-8，入参校验在写入之前，基类的查询参数与请求头能力照常可用。
 */
class JsonRequestOptionsTest {

    @Test
    @DisplayName("构造器承载请求体，读取返回同一实例")
    void constructorCarriesBody() {
        Object body = new Object();
        JsonRequestOptions options = new JsonRequestOptions(body);
        assertSame(body, options.body());
    }

    @Test
    @DisplayName("缺省编码为 UTF-8")
    void defaultCharsetIsUtf8() {
        JsonRequestOptions options = new JsonRequestOptions("{}");
        assertEquals(StandardCharsets.UTF_8, options.charset());
    }

    @Test
    @DisplayName("编码可经方法设置，链式返回本实例")
    void charsetIsSettableAndChainReturnsSelf() {
        JsonRequestOptions options = new JsonRequestOptions("{}");
        JsonRequestOptions returned = options.charset(StandardCharsets.ISO_8859_1);
        assertSame(options, returned);
        assertEquals(StandardCharsets.ISO_8859_1, options.charset());
    }

    @Test
    @DisplayName("编码为 null 时拒绝，不覆盖既有编码")
    void nullCharsetRejectedWithoutOverwrite() {
        JsonRequestOptions options = new JsonRequestOptions("{}").charset(StandardCharsets.ISO_8859_1);
        assertThrows(NullPointerException.class, () -> options.charset(null));
        assertEquals(StandardCharsets.ISO_8859_1, options.charset());
    }

    @Test
    @DisplayName("请求体为 null 时拒绝")
    void nullBodyRejected() {
        assertThrows(NullPointerException.class, () -> new JsonRequestOptions(null));
    }

    @Test
    @DisplayName("沿用基类的查询参数与请求头，链式返回本类类型")
    void inheritsBaseOptionsApi() {
        JsonRequestOptions options = new JsonRequestOptions("{}");
        JsonRequestOptions returned = options.queryParam("a", "1").addHeader("X-A", "1");
        assertSame(options, returned);
        assertEquals("1", options.queryParams().get("a"));
        assertEquals(List.of("1"), options.headers().values("X-A"));
    }
}
