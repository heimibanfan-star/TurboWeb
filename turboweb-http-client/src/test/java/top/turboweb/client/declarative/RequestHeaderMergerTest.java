package top.turboweb.client.declarative;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.message.Headers;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 请求头合并器的用例：公共头补缺、请求侧同名整体替代、
 * 头名大小写不敏感、公共头与请求侧原映射不受合并影响。
 */
class RequestHeaderMergerTest {

    @Test
    @DisplayName("请求侧未声明的头名沿用公共头取值")
    void missingNamesFallBackToCommonValues() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Trace-Id", new String[]{"t1", "t2"});
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("Authorization", new String[]{"Bearer x"});

        Headers merged = new RequestHeaderMerger(common).merge(request);

        assertEquals(List.of("t1", "t2"), merged.values("X-Trace-Id"));
        assertEquals("Bearer x", merged.get("Authorization"));
    }

    @Test
    @DisplayName("请求侧已声明的头名整体替代公共头取值")
    void presentNamesReplaceCommonValues() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Trace-Id", new String[]{"t1"});
        common.put("X-Env", new String[]{"prod"});
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("X-Trace-Id", new String[]{"r1", "r2"});

        Headers merged = new RequestHeaderMerger(common).merge(request);

        assertEquals(List.of("r1", "r2"), merged.values("X-Trace-Id"));
        assertEquals("prod", merged.get("X-Env"));
    }

    @Test
    @DisplayName("头名大小写不同视为同名替代")
    void nameMatchIsCaseInsensitive() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Trace-Id", new String[]{"t1"});
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("x-trace-id", new String[]{"r1"});

        Headers merged = new RequestHeaderMerger(common).merge(request);

        assertEquals(List.of("r1"), merged.values("X-Trace-Id"));
    }

    @Test
    @DisplayName("合并结果保留请求侧专有头名")
    void mergedResultKeepsRequestOnlyNames() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Env", new String[]{"prod"});
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("Authorization", new String[]{"Bearer x"});

        Headers merged = new RequestHeaderMerger(common).merge(request);

        assertEquals("prod", merged.get("X-Env"));
        assertEquals("Bearer x", merged.get("Authorization"));
    }

    @Test
    @DisplayName("合并不改动公共头与请求侧原映射且可重复使用")
    void mergeLeavesSourcesUntouchedAndReusable() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Trace-Id", new String[]{"t1"});
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("X-Trace-Id", new String[]{"r1"});
        RequestHeaderMerger merger = new RequestHeaderMerger(common);

        Headers merged = merger.merge(request);
        merged.set("X-Trace-Id", "dirty");
        Headers again = merger.merge(request);

        assertEquals("t1", common.get("X-Trace-Id")[0]);
        assertEquals("r1", request.get("X-Trace-Id")[0]);
        assertEquals("r1", again.get("X-Trace-Id"));
    }

    @Test
    @DisplayName("建造时深拷贝公共头与外部入参脱钩")
    void constructorDeepCopiesCommonHeaders() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Trace-Id", new String[]{"t1"});
        RequestHeaderMerger merger = new RequestHeaderMerger(common);

        common.get("X-Trace-Id")[0] = "mutated";
        common.put("X-Trace-Id", new String[]{"rewritten"});

        Headers merged = merger.merge(new LinkedHashMap<>());
        assertEquals("t1", merged.get("X-Trace-Id"));
    }

    @Test
    @DisplayName("合并结果与请求侧原映射脱钩")
    void mergedInstanceIsIsolatedFromRequest() {
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("Authorization", new String[]{"Bearer x"});

        Headers merged = new RequestHeaderMerger(new LinkedHashMap<>()).merge(request);
        request.get("Authorization")[0] = "mutated";

        assertEquals("Bearer x", merged.get("Authorization"));
    }

    @Test
    @DisplayName("无公共头时结果即请求侧头")
    void noCommonHeadersKeepsRequestHeaders() {
        Map<String, String[]> request = new LinkedHashMap<>();
        request.put("X-Trace-Id", new String[]{"t1"});

        Headers merged = new RequestHeaderMerger(new LinkedHashMap<>()).merge(request);

        assertEquals(List.of("t1"), merged.values("X-Trace-Id"));
        assertEquals(1, merged.size());
    }

    @Test
    @DisplayName("映射或条目为 null 时被拒绝")
    void nullArgumentsRejected() {
        assertThrows(NullPointerException.class, () -> new RequestHeaderMerger(null));

        Map<String, String[]> badCommon = new HashMap<>();
        badCommon.put("X-A", null);
        assertThrows(NullPointerException.class, () -> new RequestHeaderMerger(badCommon));

        RequestHeaderMerger merger = new RequestHeaderMerger(new LinkedHashMap<>());
        Map<String, String[]> badRequest = new HashMap<>();
        badRequest.put("X-A", null);
        assertThrows(NullPointerException.class, () -> merger.merge(badRequest));
    }

    @Test
    @DisplayName("请求侧头映射为 null 时按无请求侧头处理")
    void nullRequestHeadersTreatedAsAbsent() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Trace-Id", new String[]{"t1"});

        Headers merged = new RequestHeaderMerger(common).merge(null);

        assertEquals("t1", merged.get("X-Trace-Id"));
        assertEquals(1, merged.size());
    }

    @Test
    @DisplayName("两层请求侧头按优先级依次覆盖并保留未重名头")
    void higherPriorityLayerReplacesLowerPriorityValues() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Env", new String[]{"class"});
        common.put("X-Class", new String[]{"c1", "c2"});
        Map<String, String[]> lower = new LinkedHashMap<>();
        lower.put("X-Env", new String[]{"method"});
        lower.put("X-Method", new String[]{"m1"});
        Map<String, String[]> higher = new LinkedHashMap<>();
        higher.put("x-env", new String[]{"param"});
        higher.put("X-Param", new String[]{"p1"});

        Headers merged = new RequestHeaderMerger(common).merge(lower, higher);

        assertEquals(List.of("param"), merged.values("X-Env"));
        assertEquals("m1", merged.get("X-Method"));
        assertEquals(List.of("c1", "c2"), merged.values("X-Class"));
        assertEquals("p1", merged.get("X-Param"));
    }

    @Test
    @DisplayName("较高优先级层空取值数组使同名头不带取值")
    void emptyHigherPriorityValuesClearHeader() {
        Map<String, String[]> common = new LinkedHashMap<>();
        common.put("X-Class", new String[]{"c1", "c2"});
        Map<String, String[]> higher = new LinkedHashMap<>();
        higher.put("X-Class", new String[0]);

        Headers merged = new RequestHeaderMerger(common).merge(new LinkedHashMap<>(), higher);

        assertFalse(merged.contains("X-Class"));
    }
}
