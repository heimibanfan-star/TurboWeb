package top.turboweb.client.rest.assembler;

import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JsonSerializer;

/**
 * 请求装配器：按请求目标、请求方式与请求选项装配 http 请求消息，
 * 并声明所关注的请求选项类型，供发送侧按选项运行时类型择取装配器实现。
 *
 * <p>装配产出的请求消息携带请求目标与请求方式组成的请求行，
 * 以及所关注选项的查询参数与请求头；请求体内容的编码规则由实现类决定，
 * 实现类可自持序列化器等编码依赖，亦可另行定义请求体字节编码方法，接口不作约定。
 * 无请求体的选项产出内容为空的请求消息。</p>
 */
public interface RequestAssembler {

    /**
     * 装配请求消息：请求目标与请求方式组成请求行，
     * 请求选项的查询参数与请求头并入消息，请求体内容由实现类按所关注选项的类型编码承载。
     *
     * @param requestTarget  请求目标，不能为 {@code null}
     * @param method         请求方式，不能为 {@code null}
     * @param options        所关注的请求选项，不能为 {@code null}
     * @param jsonSerializer JSON 序列化器，不能为 {@code null}
     * @return 装配好的请求消息
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    HttpRequestMessage<?> assemble(RequestTarget requestTarget, HttpRequestMethod method,
                                   AbstractRequestOptions<?> options, JsonSerializer jsonSerializer);

    /**
     * 获取所关注请求选项的 class 对象，供发送侧按选项运行时类型择取装配器。
     *
     * @return 所关注请求选项的类型对象
     */
    Class<? extends AbstractRequestOptions<?>> focusedOptionsClass();
}
