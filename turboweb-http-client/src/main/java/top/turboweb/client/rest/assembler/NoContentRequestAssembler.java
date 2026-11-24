package top.turboweb.client.rest.assembler;

import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.client.rest.options.RequestOptions;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.RequestLine;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JsonSerializer;

/**
 * 无请求体的请求装配器：所关注选项为默认请求选项，装配产出请求体为空字节数组的字节请求消息。
 *
 * <p>判空、选项类型校验、查询参数并入与请求头并入等通用步骤由基类承载，
 * 本类仅按请求行产出内容为空字节数组的消息；JSON 序列化器不参与装配。</p>
 */
public class NoContentRequestAssembler extends AbstractRequestAssembler {

    private static final byte[] EMPTY_BODY = new byte[0];

    /**
     * 产出请求体为空字节数组的请求消息：请求行由请求方式与已并入查询参数的请求目标组成。
     *
     * @param requestTarget  已并入选项查询参数的请求目标
     * @param method         请求方式
     * @param options        默认请求选项
     * @param jsonSerializer JSON 序列化器，不参与本装配
     * @return 请求体为空字节数组的字节请求消息
     */
    @Override
    protected ByteRequestMessage doAssemble(RequestTarget requestTarget, HttpRequestMethod method,
                                            AbstractRequestOptions<?> options, JsonSerializer jsonSerializer) {
        return new ByteRequestMessage(new RequestLine(method, requestTarget), EMPTY_BODY);
    }

    /**
     * 获取所关注请求选项的 class 对象，为默认请求选项。
     *
     * @return {@link RequestOptions} 的类型对象
     */
    @Override
    public Class<? extends AbstractRequestOptions<?>> focusedOptionsClass() {
        return RequestOptions.class;
    }
}
