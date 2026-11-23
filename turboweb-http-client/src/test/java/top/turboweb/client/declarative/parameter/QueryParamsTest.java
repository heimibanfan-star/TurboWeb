package top.turboweb.client.declarative.parameter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 查询参数的用例：同名多值累积、建造顺序、防御性拷贝
 * 与取值列表不可变、null 条目拒绝。
 */
class QueryParamsTest {

    @Test
    @DisplayName("同名取值并入取值列表尾部按累积顺序排列")
    void sameNameValuesAccumulateInOrder() {
        QueryParams params = QueryParams.builder()
                .add("tag", "a")
                .add("size", "10")
                .add("tag", "b")
                .build();

        assertEquals(List.of("a", "b"), params.values("tag"));
        assertEquals(List.of("10"), params.values("size"));
        assertEquals(Set.of("tag", "size"), params.names());
    }

    @Test
    @DisplayName("无该参数名时返回空取值列表")
    void absentNameReturnsEmptyValues() {
        QueryParams params = QueryParams.builder().add("size", "10").build();

        assertTrue(params.values("page").isEmpty());
    }

    @Test
    @DisplayName("建造时防御性拷贝建造者后续累积不影响已构建实例")
    void buildIsDefensivelyCopied() {
        QueryParams.Builder builder = QueryParams.builder();
        builder.add("tag", "a");
        QueryParams first = builder.build();
        builder.add("tag", "b");

        assertEquals(List.of("a"), first.values("tag"));
        assertEquals(List.of("a", "b"), builder.build().values("tag"));
    }

    @Test
    @DisplayName("取值列表与参数名集合不可变")
    void viewsAreImmutable() {
        QueryParams params = QueryParams.builder().add("tag", "a").build();

        assertThrows(UnsupportedOperationException.class, () -> params.values("tag").add("b"));
        assertThrows(UnsupportedOperationException.class, () -> params.names().add("page"));
    }

    @Test
    @DisplayName("参数名或取值为 null 时被拒绝")
    void nullEntriesAreRejected() {
        QueryParams.Builder builder = QueryParams.builder();
        assertThrows(NullPointerException.class, () -> builder.add(null, "a"));
        assertThrows(NullPointerException.class, () -> builder.add("tag", null));

        QueryParams params = QueryParams.builder().add("tag", "a").build();
        assertThrows(NullPointerException.class, () -> params.values(null));
    }
}
