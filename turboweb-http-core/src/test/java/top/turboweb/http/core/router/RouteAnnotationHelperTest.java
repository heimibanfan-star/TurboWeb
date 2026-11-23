package top.turboweb.http.core.router;

import org.junit.jupiter.api.Test;
import top.turboweb.http.core.annotation.router.Delete;
import top.turboweb.http.core.annotation.router.Get;
import top.turboweb.http.core.annotation.router.Patch;
import top.turboweb.http.core.annotation.router.Post;
import top.turboweb.http.core.annotation.router.Put;
import top.turboweb.http.core.message.HttpRequestMethod;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RouteAnnotationHelper#resolve} 的请求方式标注探测边界。
 *
 * <p>本类的职责边界:把方法上唯一的一个请求方式标注解析为请求方式与标注路径的绑定;
 * 方法未标注任何请求方式标注时无绑定可给,返回 null 交由调用方决定丢弃还是拒绝;
 * 同时标注多个请求方式标注属声明冲突,直接拒绝。标注路径原样返回,不在此规整。
 */
class RouteAnnotationHelperTest {

    @Test
    void eachVerbAnnotationResolvesToItsMethodAndPath() throws Exception {
        assertBinding("get", HttpRequestMethod.GET, "/g");
        assertBinding("post", HttpRequestMethod.POST, "/p");
        assertBinding("put", HttpRequestMethod.PUT, "/u");
        assertBinding("patch", HttpRequestMethod.PATCH, "/h");
        assertBinding("delete", HttpRequestMethod.DELETE, "/d");
    }

    @Test
    void unannotatedMethodYieldsNoBinding() throws Exception {
        Method method = UnannotatedController.class.getMethod("plain");
        assertNull(RouteAnnotationHelper.resolve(method), "未标注请求方式的方法不产出绑定,由调用方决定丢弃或拒绝");
    }

    @Test
    void multipleVerbAnnotationsAreRejected() throws Exception {
        Method method = MultiVerbController.class.getMethod("both");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> RouteAnnotationHelper.resolve(method), "一个方法带多个请求方式标注属声明冲突");
        assertEquals("Route method both declares multiple request method annotations", error.getMessage());
    }

    @Test
    void annotationPathIsReturnedVerbatim() throws Exception {
        RouteBinding binding = RouteAnnotationHelper.resolve(PathValueController.class.getMethod("rawPath"));
        assertEquals("api/users/", binding.path(), "标注路径原样返回,补前导裁尾归路径规整方");
    }

    @Test
    void defaultAnnotationValueIsReturnedVerbatim() throws Exception {
        RouteBinding binding = RouteAnnotationHelper.resolve(PathValueController.class.getMethod("defaultPath"));
        assertEquals("/", binding.path(), "标注未给值时取注解缺省值,同样原样返回不在此规整");
    }

    @Test
    void helperIsAPrivateConstructorUtility() throws Exception {
        var constructor = RouteAnnotationHelper.class.getDeclaredConstructor();
        assertTrue(Modifier.isPrivate(constructor.getModifiers()), "工具类构造器私有");
        constructor.setAccessible(true);
        assertNotNull(constructor.newInstance(), "构造器可为覆盖率测试实例化");
    }

    private static void assertBinding(String methodName, HttpRequestMethod expectedMethod, String expectedPath)
            throws Exception {
        RouteBinding binding = RouteAnnotationHelper.resolve(VerbController.class.getMethod(methodName));
        assertNotNull(binding, "标注方法应产出绑定:" + methodName);
        assertEquals(expectedMethod, binding.method(), "请求方式标注映射为对应的方法枚举:" + methodName);
        assertEquals(expectedPath, binding.path(), "标注路径原样随绑定返回:" + methodName);
    }

    public static class VerbController {

        @Get("/g")
        public String get() {
            return "";
        }

        @Post("/p")
        public String post() {
            return "";
        }

        @Put("/u")
        public String put() {
            return "";
        }

        @Patch("/h")
        public String patch() {
            return "";
        }

        @Delete("/d")
        public String delete() {
            return "";
        }
    }

    public static class UnannotatedController {

        public String plain() {
            return "";
        }
    }

    public static class MultiVerbController {

        @Get("/g")
        @Post("/p")
        public String both() {
            return "";
        }
    }

    public static class PathValueController {

        @Get("api/users/")
        public String rawPath() {
            return "";
        }

        @Get
        public String defaultPath() {
            return "";
        }
    }
}
