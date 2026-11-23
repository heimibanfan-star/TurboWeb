package top.turboweb.client.declarative;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.declarative.parameter.PathParams;
import top.turboweb.http.core.message.RequestTarget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 远程请求目标的用例：占位段切分与渲染、取值转义、
 * 纯路径校验与结尾斜杠归一。
 */
class RequestTargetPatternTest {

    @Test
    @DisplayName("无占位段时目标串单段原样渲染")
    void plainTargetRendersAsIs() {
        RequestTargetPattern target = new RequestTargetPattern("/order/detail");

        assertFalse(target.hasParams());
        assertEquals("/order/detail", target.target());
        assertEquals("/order/detail", target.toRequestTarget(PathParams.builder().build()).raw());
    }

    @Test
    @DisplayName("占位段按路径参数渲染为取值")
    void paramsRenderIntoSegments() {
        RequestTargetPattern target = new RequestTargetPattern("/order/:id/detail/:name");

        assertTrue(target.hasParams());
        RequestTarget rendered = target.toRequestTarget(PathParams.builder()
                .add("id", "9")
                .add("name", "abc")
                .build());
        assertEquals("/order/9/detail/abc", rendered.raw());
    }

    @Test
    @DisplayName("参数段收尾时末段文字为空串且渲染完整")
    void trailingParamSegmentRendersFully() {
        RequestTargetPattern target = new RequestTargetPattern("/order/:id");

        assertTrue(target.hasParams());
        assertEquals("/order/9", target.toRequestTarget(PathParams.builder()
                .add("id", "9")
                .build()).raw());
    }

    @Test
    @DisplayName("渲染取值做百分号转义保证路径段完整")
    void paramValueIsPercentEncoded() {
        RequestTargetPattern target = new RequestTargetPattern("/file/:name");

        assertEquals("/file/a%20b%2Fc", target.toRequestTarget(PathParams.builder()
                .add("name", "a b/c")
                .build()).raw());
    }

    @Test
    @DisplayName("参数段无对应取值时渲染被拒绝")
    void missingParamIsRejected() {
        RequestTargetPattern target = new RequestTargetPattern("/order/:id/detail");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> target.toRequestTarget(PathParams.builder().add("name", "abc").build()));
        assertEquals("missing path param: id", error.getMessage());
    }

    @Test
    @DisplayName("结尾斜杠归一剥离，根路径保持斜杠")
    void trailingSlashIsNormalized() {
        RequestTargetPattern trailing = new RequestTargetPattern("/order/:id/");
        assertEquals("/order/9", trailing.toRequestTarget(PathParams.builder()
                .add("id", "9")
                .build()).raw());

        RequestTargetPattern root = new RequestTargetPattern("/");
        assertEquals("/", root.toRequestTarget(PathParams.builder().build()).raw());
    }

    @Test
    @DisplayName("冒号后紧跟斜杠或串尾的冒号不视为占位段")
    void colonWithoutNameIsLiteral() {
        RequestTargetPattern target = new RequestTargetPattern("/a:/b:");

        assertFalse(target.hasParams());
        assertEquals("/a:/b:", target.toRequestTarget(PathParams.builder().build()).raw());
    }

    @Test
    @DisplayName("目标串含查询段或片段时建造被拒绝")
    void queryOrFragmentIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new RequestTargetPattern("/order/:id?size=10"));
        assertThrows(IllegalArgumentException.class,
                () -> new RequestTargetPattern("/order/:id#top"));
    }

    @Test
    @DisplayName("目标串与路径参数为 null 时被拒绝")
    void nullInputsAreRejected() {
        assertThrows(NullPointerException.class, () -> new RequestTargetPattern(null));
        RequestTargetPattern target = new RequestTargetPattern("/order/:id");
        assertThrows(NullPointerException.class, () -> target.toRequestTarget(null));
    }
}
