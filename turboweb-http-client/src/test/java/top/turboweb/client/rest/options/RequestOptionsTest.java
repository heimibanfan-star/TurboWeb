package top.turboweb.client.rest.options;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.message.Headers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 请求选项的用例：查询参数按添加顺序累积、同名后写覆盖，
 * 请求头替换覆盖全部取值、追加保留顺序，快照与内部脱钩，链式返回本实例。
 */
class RequestOptionsTest {

    private final TestOptions options = new TestOptions();

    /**
     * 自类型用例载体：链式方法应返回本子类型而非父类型。
     */
    static class TestOptions extends AbstractRequestOptions<TestOptions> {
    }

    @Test
    @DisplayName("查询参数按添加顺序累积，同名后写覆盖先写")
    void queryParamsAccumulateInOrderAndLaterWins() {
        options.queryParam("a", "1").queryParam("b", "2").queryParam("a", "3");
        Map<String, String> params = options.queryParams();
        assertEquals(List.of("a", "b"), List.copyOf(params.keySet()));
        assertEquals("3", params.get("a"));
        assertEquals("2", params.get("b"));
    }

    @Test
    @DisplayName("批量查询参数并入，同名以批量取值为准")
    void bulkQueryParamsMergeAndOverride() {
        options.queryParam("a", "1");
        Map<String, String> batch = new LinkedHashMap<>();
        batch.put("a", "2");
        batch.put("c", "3");
        options.queryParams(batch);
        Map<String, String> params = options.queryParams();
        assertEquals(List.of("a", "c"), List.copyOf(params.keySet()));
        assertEquals("2", params.get("a"));
        assertEquals("3", params.get("c"));
    }

    @Test
    @DisplayName("查询参数快照不可变且与内部脱钩")
    void queryParamsSnapshotIsImmutableAndDetached() {
        options.queryParam("a", "1");
        Map<String, String> snapshot = options.queryParams();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.put("b", "2"));
        options.queryParam("b", "2");
        assertNull(snapshot.get("b"));
        assertEquals("1", snapshot.get("a"));
    }

    @Test
    @DisplayName("单值请求头替换先前值")
    void singleHeaderValueReplaces() {
        options.header("X-Trace", "1");
        options.header("X-Trace", "2");
        assertEquals(List.of("2"), options.headers().values("X-Trace"));
    }

    @Test
    @DisplayName("多值请求头替换覆盖同名全部取值，头名按后写原文")
    void multiHeaderValuesReplaceAll() {
        options.addHeader("Accept", "a");
        options.header("accept", "b", "c");
        assertEquals(List.of("b", "c"), options.headers().values("ACCEPT"));
        assertEquals(1, options.headers().names().size());
        assertEquals("accept", options.headers().names().iterator().next());
    }

    @Test
    @DisplayName("追加请求头保留取值顺序")
    void addHeaderAppendsValuesInOrder() {
        options.addHeader("Vary", "Origin");
        options.addHeader("Vary", "User-Agent", "Accept-Encoding");
        assertEquals(List.of("Origin", "User-Agent", "Accept-Encoding"),
                options.headers().values("Vary"));
    }

    @Test
    @DisplayName("替换时取值为空即删除该头")
    void emptyHeaderValuesRemoveHeader() {
        options.header("X-Drop", "1");
        options.header("X-Drop");
        assertFalse(options.headers().contains("X-Drop"));
    }

    @Test
    @DisplayName("追加时取值为空不产生头条目")
    void emptyAddHeaderValuesLeaveNoEntry() {
        options.addHeader("X-Empty");
        assertFalse(options.headers().contains("X-Empty"));
        assertEquals(0, options.headers().size());
    }

    @Test
    @DisplayName("请求头快照与内部脱钩")
    void headersSnapshotDetached() {
        options.header("X-A", "1");
        Headers snapshot = options.headers();
        snapshot.set("X-A", "9");
        snapshot.set("X-B", "1");
        assertEquals("1", options.headers().get("X-A"));
        assertFalse(options.headers().contains("X-B"));
    }

    @Test
    @DisplayName("默认实现可直接实例化，链式返回本类类型")
    void defaultOptionsChainReturnsOwnType() {
        RequestOptions defaults = new RequestOptions();
        RequestOptions returned = defaults.queryParam("a", "1").addHeader("X-A", "1");
        assertSame(defaults, returned);
        assertEquals("1", defaults.queryParams().get("a"));
        assertEquals(List.of("1"), defaults.headers().values("X-A"));
    }

    @Test
    @DisplayName("链式调用返回子类实例")
    void chainingReturnsSubtypeInstance() {
        TestOptions returned = options.queryParam("a", "1")
                .queryParams(Map.of("b", "2"))
                .header("X-A", "1")
                .addHeader("X-B", "2");
        assertSame(options, returned);
    }

    @Test
    @DisplayName("取值含 null 时整组拒绝，不产生部分写入")
    void nullValueLeavesNoPartialWrite() {
        options.header("X-A", "1");
        assertThrows(NullPointerException.class, () -> options.header("X-A", "2", null));
        assertEquals(List.of("1"), options.headers().values("X-A"));
        assertThrows(NullPointerException.class, () -> options.addHeader("X-A", "2", null));
        assertEquals(List.of("1"), options.headers().values("X-A"));
    }

    @Test
    @DisplayName("入参为 null 时拒绝")
    void nullArgumentsRejected() {
        assertThrows(NullPointerException.class, () -> options.queryParam(null, "1"));
        assertThrows(NullPointerException.class, () -> options.queryParam("a", null));
        assertThrows(NullPointerException.class, () -> options.queryParams(null));
        assertThrows(NullPointerException.class, () -> options.header(null, "1"));
        assertThrows(NullPointerException.class, () -> options.header("X-A", (String[]) null));
        assertThrows(NullPointerException.class, () -> options.addHeader("X-A", (String) null));
        assertThrows(NullPointerException.class, () -> options.addHeader(null, "1"));
    }
}
