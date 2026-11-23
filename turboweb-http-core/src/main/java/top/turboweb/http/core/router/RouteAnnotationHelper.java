package top.turboweb.http.core.router;

import top.turboweb.http.core.annotation.router.Delete;
import top.turboweb.http.core.annotation.router.Get;
import top.turboweb.http.core.annotation.router.Patch;
import top.turboweb.http.core.annotation.router.Post;
import top.turboweb.http.core.annotation.router.Put;
import top.turboweb.http.core.message.HttpRequestMethod;

import java.lang.reflect.Method;

/**
 * 请求方式标注的解析助手:把方法上的请求方式标注解析为请求方式与路径的绑定
 *
 * <p>五种请求方式标注与各自的请求方式一一对应,标注路径原样随绑定返回,不在此规整。
 * 方法未标注任何请求方式标注时无绑定可给,返回 null 交由调用方决定丢弃还是拒绝;
 * 一个方法同时标注多个请求方式标注属声明冲突,直接拒绝。</p>
 */
public class RouteAnnotationHelper {

    private RouteAnnotationHelper() {
    }

    /**
     * 解析方法上的请求方式标注
     *
     * @param method 待解析的方法
     * @return 请求方式与标注路径的绑定;方法未标注任何请求方式标注时返回 null
     * @throws IllegalArgumentException 方法同时标注多个请求方式标注
     */
    public static RouteBinding resolve(Method method) {
        RouteBinding binding = null;
        int count = 0;
        if (method.isAnnotationPresent(Get.class)) {
            count++;
            binding = new RouteBinding(HttpRequestMethod.GET, method.getAnnotation(Get.class).value());
        }
        if (method.isAnnotationPresent(Post.class)) {
            count++;
            binding = new RouteBinding(HttpRequestMethod.POST, method.getAnnotation(Post.class).value());
        }
        if (method.isAnnotationPresent(Put.class)) {
            count++;
            binding = new RouteBinding(HttpRequestMethod.PUT, method.getAnnotation(Put.class).value());
        }
        if (method.isAnnotationPresent(Patch.class)) {
            count++;
            binding = new RouteBinding(HttpRequestMethod.PATCH, method.getAnnotation(Patch.class).value());
        }
        if (method.isAnnotationPresent(Delete.class)) {
            count++;
            binding = new RouteBinding(HttpRequestMethod.DELETE, method.getAnnotation(Delete.class).value());
        }
        if (count > 1) {
            throw new IllegalArgumentException(
                    "Route method " + method.getName() + " declares multiple request method annotations");
        }
        return binding;
    }
}
