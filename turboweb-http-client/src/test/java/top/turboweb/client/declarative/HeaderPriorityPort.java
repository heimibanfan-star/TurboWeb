package top.turboweb.client.declarative;

import top.turboweb.client.declarative.annotation.CommonHeader;
import top.turboweb.client.declarative.annotation.CommonHeaders;
import top.turboweb.http.core.annotation.binder.HeaderParam;
import top.turboweb.http.core.annotation.router.Get;

/**
 * 请求头优先级用例的端口夹具：类型级与方法级各带公共头，
 * 方法参数带参数级请求头，另有一个方法以空取值声明清除类型级头。
 */
@CommonHeaders({
        @CommonHeader(name = "X-Env", values = {"class"}),
        @CommonHeader(name = "X-Class", values = {"c1", "c2"}),
        @CommonHeader(name = "X-Same", values = {"s1"}),
        @CommonHeader(name = "x-same", values = {"s2"})
})
public interface HeaderPriorityPort {

    @Get("/detail")
    @CommonHeaders({
            @CommonHeader(name = "X-Env", values = {"method"}),
            @CommonHeader(name = "X-Method", values = {"m1"})
    })
    String detail(@HeaderParam("X-Env") String env,
                  @HeaderParam("X-Param") String first,
                  @HeaderParam("x-param") String second);

    @Get("/clear")
    @CommonHeaders({
            @CommonHeader(name = "X-Class")
    })
    String clear(@HeaderParam("X-Env") String env);
}
