package top.turboweb.client.rest.assembler;

import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.http.core.uri.URIBuilder;
import top.turboweb.serializer.JsonSerializer;

import java.net.URISyntaxException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 请求装配器的抽象基类：装配的通用步骤在此实现，请求消息的产出交由子类 {@link #doAssemble} 完成。
 *
 * <p>装配模板按序执行：参数判空；校验选项类型与所关注选项类型一致，不符时拒绝；
 * 将选项查询参数并入请求目标——选项无查询参数时目标原文不解析、原样保留，
 * 有参数时经 {@link URIBuilder} 重建查询串：目标既有参数按原顺序保留（同名多值全部保留），
 * 与选项同名者移除后以选项取值追加于查询尾部，选项新增参数按选项添加顺序追加，
 * 参数名与取值按百分号转义渲染，目标原文无法按 URI 语法解析时拒绝；
 * 调用 {@link #doAssemble} 产出消息；选项请求头逐项并入消息，同名多值保持顺序。</p>
 *
 * @param <O> 所关注的请求选项类型
 */
public abstract class AbstractRequestAssembler<O extends AbstractRequestOptions<?>>
        implements RequestAssembler<O> {

    /**
     * 装配的模板实现：判空、选项类型校验、查询参数并入与请求头并入在基类完成，
     * 消息产出交由 {@link #doAssemble}。
     *
     * @param requestTarget  请求目标，不能为 {@code null}
     * @param method         请求方式，不能为 {@code null}
     * @param options        所关注的请求选项，不能为 {@code null}
     * @param jsonSerializer JSON 序列化器，不能为 {@code null}
     * @return 装配好的字节请求消息
     * @throws NullPointerException     当任一参数为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code options} 与所关注选项类型不符，
     *                                  或选项带查询参数且目标原文无法按 URI 语法解析时抛出
     */
    @Override
    public final ByteRequestMessage assemble(RequestTarget requestTarget, HttpRequestMethod method,
                                             O options, JsonSerializer jsonSerializer) {
        Objects.requireNonNull(requestTarget, "requestTarget must not be null");
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(options, "options must not be null");
        Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
        if (!focusedOptionsClass().isInstance(options)) {
            throw new IllegalArgumentException(
                    "options must be " + focusedOptionsClass().getName() + ": " + options.getClass().getName());
        }
        ByteRequestMessage message = doAssemble(
                mergeQueryParams(requestTarget, options.queryParams()), method, options, jsonSerializer);
        for (Map.Entry<String, List<String>> entry : options.headers().asMap().entrySet()) {
            for (String value : entry.getValue()) {
                message.headers().add(entry.getKey(), value);
            }
        }
        return message;
    }

    /**
     * 具体装配：以并入选项查询参数后的请求目标与请求方式组成请求行并产出请求消息，
     * 请求体内容的承载规则由实现类决定。
     *
     * <p>选项的请求头由基类并入返回的消息，实现类无须处理。</p>
     *
     * @param requestTarget  已并入选项查询参数的请求目标
     * @param method         请求方式
     * @param options        与所关注选项类型一致的请求选项
     * @param jsonSerializer JSON 序列化器
     * @return 装配好的字节请求消息
     */
    protected abstract ByteRequestMessage doAssemble(RequestTarget requestTarget, HttpRequestMethod method,
                                                     O options, JsonSerializer jsonSerializer);

    /**
     * 将选项查询参数并入请求目标，产出新的请求目标：经 {@link URIBuilder} 重建查询串，
     * 同名参数移除后以选项取值追加于尾部，新增参数按选项添加顺序追加；
     * 选项无参数时原样返回入参目标，不做解析。
     */
    private static RequestTarget mergeQueryParams(RequestTarget requestTarget, Map<String, String> optionsParams) {
        if (optionsParams.isEmpty()) {
            return requestTarget;
        }
        try {
            URIBuilder builder = new URIBuilder(requestTarget.raw());
            optionsParams.forEach(builder::setParameter);
            return new RequestTarget(builder.toString());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(
                    "request target raw is not a valid URI: " + requestTarget.raw(), e);
        }
    }
}
