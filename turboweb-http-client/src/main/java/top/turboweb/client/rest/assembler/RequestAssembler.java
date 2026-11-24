package top.turboweb.client.rest.assembler;

import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JsonSerializer;

/**
 * 请求装配器：按请求目标、请求方式与请求选项装配 http 请求消息，
 * 并声明所关注的请求选项类型，供发送侧按选项运行时类型择取装配器实现。
 *
 * <p>装配产出的请求消息统一为 {@link ByteRequestMessage}：请求行携带请求目标与请求方式，
 * 请求体一律以字节数组承载，无请求体的选项产出内容为空字节数组的消息；
 * 所关注选项的查询参数与请求头并入消息。请求体内容的编码规则由实现类决定，
 * 实现类可自持序列化器等编码依赖，亦可另行定义请求体字节编码方法，接口不作约定。</p>
 *
 * <p>类型参数为所关注的请求选项类型：装配入参与 {@link #focusedOptionsClass()}
 * 共用该类型参数，实现类按具体类型接收选项、无须自行强转，所关注类型与装配实例类型
 * 在编译期绑定。</p>
 *
 * @param <O> 所关注的请求选项类型
 */
public interface RequestAssembler<O extends AbstractRequestOptions<?>> {

    /**
     * 装配请求消息：请求目标与请求方式组成请求行，
     * 请求选项的查询参数与请求头并入消息，请求体字节由实现类按所关注选项的类型编码承载。
     *
     * @param requestTarget  请求目标，不能为 {@code null}
     * @param method         请求方式，不能为 {@code null}
     * @param options        所关注的请求选项，不能为 {@code null}
     * @param jsonSerializer JSON 序列化器，不能为 {@code null}
     * @return 装配好的字节请求消息
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    ByteRequestMessage assemble(RequestTarget requestTarget, HttpRequestMethod method,
                                O options, JsonSerializer jsonSerializer);

    /**
     * 获取所关注请求选项的 class 对象，供装配模板校验入参类型。
     *
     * @return 所关注请求选项的类型对象
     */
    Class<O> focusedOptionsClass();
}
