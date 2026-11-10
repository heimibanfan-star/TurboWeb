package top.turboweb.client;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 路径参数的用例：建造者累积与读出、同名覆盖、
 * 构建后与源累积脱钩、取值判空。
 */
class RemotePathParamsTest {

    @Test
    @DisplayName("建造者累积的条目按建造顺序读出")
    void builderEntriesExposeInOrder() {
        RemotePathParams params = RemotePathParams.builder()
                .add("id", "9")
                .add("name", "abc")
                .build();

        assertEquals("9", params.value("id"));
        assertEquals("abc", params.value("name"));
        assertTrue(params.names().contains("id"));
        assertNull(params.value("missing"));
    }

    @Test
    @DisplayName("同名后建条目覆盖先前取值")
    void laterEntryOverridesSameName() {
        RemotePathParams params = RemotePathParams.builder()
                .add("id", "1")
                .add("id", "2")
                .build();

        assertEquals("2", params.value("id"));
    }

    @Test
    @DisplayName("构建后源建造者继续累积不渗入已建实例")
    void builtInstanceIsIsolatedFromBuilder() {
        RemotePathParams.Builder builder = RemotePathParams.builder().add("id", "9");
        RemotePathParams params = builder.build();
        builder.add("name", "abc");

        assertEquals("9", params.value("id"));
        assertNull(params.value("name"));
    }

    @Test
    @DisplayName("参数名集合为不可变视图")
    void namesViewIsImmutable() {
        RemotePathParams params = RemotePathParams.builder().add("id", "9").build();
        assertThrows(UnsupportedOperationException.class, () -> params.names().add("name"));
    }

    @Test
    @DisplayName("参数名与取值为 null 时被拒绝")
    void nullNameOrValueIsRejected() {
        RemotePathParams.Builder builder = RemotePathParams.builder();
        assertThrows(NullPointerException.class, () -> builder.add(null, "9"));
        assertThrows(NullPointerException.class, () -> builder.add("id", null));
    }

    @Test
    @DisplayName("取值查询的参数名为 null 时被拒绝")
    void nullQueryNameIsRejected() {
        RemotePathParams params = RemotePathParams.builder().add("id", "9").build();
        assertThrows(NullPointerException.class, () -> params.value(null));
    }

    @Test
    @DisplayName("源映射突变不渗入已建实例")
    void builtInstanceIsIsolatedFromSourceMap() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("id", "9");
        RemotePathParams.Builder builder = RemotePathParams.builder();
        source.forEach(builder::add);
        RemotePathParams params = builder.build();

        source.put("id", "mutated");

        assertEquals("9", params.value("id"));
    }
}
