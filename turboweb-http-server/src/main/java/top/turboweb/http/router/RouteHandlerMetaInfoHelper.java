package top.turboweb.http.router;

import io.netty.handler.codec.http.HttpMethod;
import top.turboweb.http.core.router.PathHelper;
import top.turboweb.http.core.router.RouteAnnotationHelper;
import top.turboweb.http.core.router.RouteBinding;
import top.turboweb.http.core.annotation.router.Route;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 路由处理器元信息解析助手
 */
public class RouteHandlerMetaInfoHelper {

    private RouteHandlerMetaInfoHelper() {
    }

    /**
     * 解析路由类上标注了请求方式注解的公有方法,生成处理器元信息列表
     *
     * <p>url 按四级合并:登记表 baseUrl、路由实例前缀、类级 Route 路径、方法级请求方式注解路径;
     * 前缀排在 baseUrl 之后、类级路径之前,null 与空串前缀不占位。
     *
     * @param baseUrl 基础路径,null 按空串处理
     * @param routeInstance 路由实例,承载处理器实例、路由类与可选前缀,不能为 null
     * @return 元信息列表,按 url、方法名、参数表升序
     * @throws NullPointerException     routeInstance 为 null
     * @throws IllegalArgumentException 某方法同时标注多个请求方式注解;
     *                                  或某段路径含连续的 /,属非法路径;或各级都提不出段,
     *                                  合并退化成不受支持的根路径
     */
    public static List<RouteHandlerMetaInfo> parse(String baseUrl, RouteInstance routeInstance) {
        Objects.requireNonNull(routeInstance, "The route handler instance must not be null");
        Class<?> routeClass = routeInstance.targetClass();
        String classPath = routeClass.isAnnotationPresent(Route.class)
                ? routeClass.getAnnotation(Route.class).value()
                : "";
        List<RouteHandlerMetaInfo> infos = new ArrayList<>();
        for (Method method : routeClass.getMethods()) {
            RouteBinding binding = RouteAnnotationHelper.resolve(method);
            if (binding == null) {
                continue;
            }
            // 四级一次合并:中间结果退化成根路径不算非法,只有最终结果退化成根路径才拒
            String url = PathHelper.mergePath(baseUrl, routeInstance.prefix(), classPath, binding.path());
            infos.add(new RouteHandlerMetaInfo(url, routeInstance.instance(), routeClass, method,
                    HttpMethod.valueOf(binding.method().name())));
        }
        infos.sort(Comparator.comparing(RouteHandlerMetaInfo::url)
                .thenComparing(info -> info.method().getName())
                .thenComparing(info -> Arrays.toString(info.method().getParameterTypes())));
        return infos;
    }
}
