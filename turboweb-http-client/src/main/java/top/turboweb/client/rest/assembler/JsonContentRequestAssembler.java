package top.turboweb.client.rest.assembler;

import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.client.rest.options.JsonRequestOptions;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.RequestLine;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JsonSerializer;

/**
 * JSON 请求体的装配器：所关注选项为 JSON 请求选项，装配产出请求体为字节数组的请求消息，
 * 并随体写入与之配对的 Content-Type 头。
 *
 * <p>请求体对象交 JSON 序列化器序列化为文本，再按选项字符集渲染为字节数组；
 * Content-Type 恒为 {@code application/json} 并携 charset 参数，参数取值与体字节
 * 同源派生自选项字符集，缺省 UTF-8。</p>
 *
 * <p>请求体与其 Content-Type 成对产出，选项自行声明 Content-Type 时无法保证两者一致，装配拒绝；
 * 序列化器抛出的异常原样透传。判空、选项类型校验、查询参数并入与其余请求头并入由基类承载。</p>
 */
public class JsonContentRequestAssembler extends AbstractRequestAssembler {

    private static final String CONTENT_TYPE = "Content-Type";
    private static final String JSON_CONTENT_TYPE_PREFIX = "application/json; charset=";

    /**
     * 装配 JSON 请求消息：请求行由请求方式与已并入查询参数的请求目标组成，
     * 请求体为序列化文本按选项字符集渲染的字节数组，Content-Type 随体写入消息头。
     *
     * @param requestTarget  已并入选项查询参数的请求目标
     * @param method         请求方式
     * @param options        JSON 请求选项
     * @param jsonSerializer JSON 序列化器，用于序列化请求体对象
     * @return 请求体为字节数组的请求消息
     * @throws IllegalArgumentException 当选项声明了 Content-Type
     */
    @Override
    protected HttpRequestMessage<?> doAssemble(RequestTarget requestTarget, HttpRequestMethod method,
                                               AbstractRequestOptions<?> options, JsonSerializer jsonSerializer) {
        JsonRequestOptions json = (JsonRequestOptions) options;
        if (json.headers().get(CONTENT_TYPE) != null) {
            throw new IllegalArgumentException(
                    "options must not declare Content-Type, the json assembler sets it with the body");
        }
        byte[] body = jsonSerializer.beanToJson(json.body()).getBytes(json.charset());
        HttpRequestMessage<byte[]> message =
                new HttpRequestMessage<>(new RequestLine(method, requestTarget), body);
        message.headers().set(CONTENT_TYPE, JSON_CONTENT_TYPE_PREFIX + json.charset().name());
        return message;
    }

    /**
     * 获取所关注请求选项的 class 对象，为 JSON 请求选项。
     *
     * @return {@link JsonRequestOptions} 的类型对象
     */
    @Override
    public Class<? extends AbstractRequestOptions<?>> focusedOptionsClass() {
        return JsonRequestOptions.class;
    }
}
