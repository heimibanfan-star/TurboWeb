package top.turboweb.client;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.RequestTarget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 远程请求目标的用例：占位段切分与渲染、取值转义、
 * 纯路径校验与结尾斜杠归一。
 */
class RemoteRequestTargetTest {

    @Test
    @DisplayName("无占位段时目标串单段原样渲染")
    void plainTargetRendersAsIs() {
        RemoteRequestTarget target = new RemoteRequestTarget("/order/detail");

        assertFalse(target.hasParams());
        assertEquals("/order/detail", target.target());
        assertEquals("/order/detail", target.toRequestTarget(RemotePathParams.builder().build()).raw());
    }

    @Test
    @DisplayName("占位段按路径参数渲染为取值")
    void paramsRenderIntoSegments() {
        RemoteRequestTarget target = new RemoteRequestTarget("/order/:id/detail/:name");

        assertTrue(target.hasParams());
        RequestTarget rendered = target.toRequestTarget(RemotePathParams.builder()
                .add("id", "9")
                .add("name", "abc")
                .build());
        assertEquals("/order/9/detail/abc", rendered.raw());
    }

    @Test
    @DisplayName("参数段收尾时末段文字为空串且渲染完整")
    void trailingParamSegmentRendersFully() {
        RemoteRequestTarget target = new RemoteRequestTarget("/order/:id");

        assertTrue(target.hasParams());
        assertEquals("/order/9", target.toRequestTarget(RemotePathParams.builder()
                .add("id", "9")
                .build()).raw());
    }

    @Test
    @DisplayName("渲染取值做百分号转义保证路径段完整")
    void paramValueIsPercentEncoded() {
        RemoteRequestTarget target = new RemoteRequestTarget("/file/:name");

        assertEquals("/file/a%20b%2Fc", target.toRequestTarget(RemotePathParams.builder()
                .add("name", "a b/c")
                .build()).raw());
    }

    @Test
    @DisplayName("参数段无对应取值时渲染被拒绝")
    void missingParamIsRejected() {
        RemoteRequestTarget target = new RemoteRequestTarget("/order/:id/detail");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> target.toRequestTarget(RemotePathParams.builder().add("name", "abc").build()));
        assertEquals("missing path param: id", error.getMessage());
    }

    @Test
    @DisplayName("结尾斜杠归一剥离，根路径保持斜杠")
    void trailingSlashIsNormalized() {
        RemoteRequestTarget trailing = new RemoteRequestTarget("/order/:id/");
        assertEquals("/order/9", trailing.toRequestTarget(RemotePathParams.builder()
                .add("id", "9")
                .build()).raw());

        RemoteRequestTarget root = new RemoteRequestTarget("/");
        assertEquals("/", root.toRequestTarget(RemotePathParams.builder().build()).raw());
    }

    @Test
    @DisplayName("冒号后紧跟斜杠或串尾的冒号不视为占位段")
    void colonWithoutNameIsLiteral() {
        RemoteRequestTarget target = new RemoteRequestTarget("/a:/b:");

        assertFalse(target.hasParams());
        assertEquals("/a:/b:", target.toRequestTarget(RemotePathParams.builder().build()).raw());
    }

    @Test
    @DisplayName("目标串含查询段或片段时建造被拒绝")
    void queryOrFragmentIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new RemoteRequestTarget("/order/:id?size=10"));
        assertThrows(IllegalArgumentException.class,
                () -> new RemoteRequestTarget("/order/:id#top"));
    }

    @Test
    @DisplayName("目标串与路径参数为 null 时被拒绝")
    void nullInputsAreRejected() {
        assertThrows(NullPointerException.class, () -> new RemoteRequestTarget(null));
        RemoteRequestTarget target = new RemoteRequestTarget("/order/:id");
        assertThrows(NullPointerException.class, () -> target.toRequestTarget(null));
    }
}
