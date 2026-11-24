package top.turboweb.client.rest;

import top.turboweb.client.core.HttpClientEngine;
import top.turboweb.client.rest.assembler.FormContentRequestAssembler;
import top.turboweb.client.rest.assembler.JsonContentRequestAssembler;
import top.turboweb.client.rest.assembler.NoContentRequestAssembler;
import top.turboweb.client.rest.assembler.RequestAssembler;
import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.client.rest.options.FormRequestOptions;
import top.turboweb.client.rest.options.JsonRequestOptions;
import top.turboweb.client.rest.options.RequestOptions;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.serializer.JsonSerializer;

import java.util.Map;
import java.util.Objects;

/**
 * rest 风格的 http 客户端门面：在 {@link HttpClientEngine} 之上提供
 * {@code get}、{@code post}、{@code put}、{@code delete}、{@code patch}
 * 五族便捷入口与通用 {@link #request(String, HttpRequestMethod, AbstractRequestOptions)} 入口，
 * 每族与通用入口均提供携带请求选项与不携带请求选项两个重载。
 *
 * <p>请求选项统一以 {@link AbstractRequestOptions} 的子类承载：默认选项 {@link RequestOptions}
 * 不带请求体，{@link FormRequestOptions} 承载表单字段，{@link JsonRequestOptions} 承载待序列化为
 * JSON 的请求体。发送侧按选项的运行时类型择取对应的请求装配器，由装配器将选项的查询参数与
 * 请求头并入请求消息，并按选项类型产出请求体与 Content-Type；表单与 JSON 请求体的编码规则、
 * 选项查询参数与既有请求目标查询串的合并口径均由装配器定义。未登记装配器的选项类型拒绝装配。
 * 请求方式不按是否携带请求体裁剪，GET、DELETE 等方式同样允许携带，是否接受由服务端裁决。</p>
 *
 * <p>携带 baseUrl 时请求路径与 baseUrl 拼接为完整目标（baseUrl 去尾部斜杠、
 * 路径补前导斜杠）；未携带时路径须为绝对地址，由引擎校验。响应包装为 {@link ClientResult} 返回，
 * 状态码裁决经 {@link ClientResult#response()} 读取，响应体经其结果方法按需解码。
 * 本类自身无可变状态，可多线程共用；传输资源随引擎生命周期，由引擎侧 {@code close()} 释放。</p>
 */
public class RestHttpClient {

    private static final byte[] EMPTY_BODY = new byte[0];

    /**
     * 请求装配器登记表：选项类型到装配器的映射，按选项运行时类型精确择取。
     * 装配器均无可变状态，静态登记一份复用。
     */
    private static final Map<Class<? extends AbstractRequestOptions<?>>, RequestAssembler> ASSEMBLERS =
            Map.of(
                    RequestOptions.class, new NoContentRequestAssembler(),
                    FormRequestOptions.class, new FormContentRequestAssembler(),
                    JsonRequestOptions.class, new JsonContentRequestAssembler());

    private final HttpClientEngine engine;
    private final String baseUrl;
    private final JsonSerializer jsonSerializer;

    /**
     * 建立客户端，无 baseUrl，使用默认 JSON 序列化器。
     *
     * @param engine 传输引擎，不能为 {@code null}
     * @throws NullPointerException 当 {@code engine} 为 {@code null} 时抛出
     */
    public RestHttpClient(HttpClientEngine engine) {
        this(engine, null);
    }

    /**
     * 建立客户端，使用默认 JSON 序列化器。
     *
     * @param engine  传输引擎，不能为 {@code null}
     * @param baseUrl 基础地址；为 {@code null} 或空串表示不拼接，
     *                非空时去尾部斜杠后与请求路径拼接
     * @throws NullPointerException 当 {@code engine} 为 {@code null} 时抛出
     */
    public RestHttpClient(HttpClientEngine engine, String baseUrl) {
        this(engine, baseUrl, new JacksonJsonSerializer());
    }

    /**
     * 建立客户端。
     *
     * @param engine         传输引擎，不能为 {@code null}
     * @param baseUrl        基础地址；为 {@code null} 或空串表示不拼接，
     *                       非空时去尾部斜杠后与请求路径拼接
     * @param jsonSerializer JSON 序列化器，不能为 {@code null}
     * @throws NullPointerException 当 {@code engine} 或 {@code jsonSerializer} 为 {@code null} 时抛出
     */
    public RestHttpClient(HttpClientEngine engine, String baseUrl, JsonSerializer jsonSerializer) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.jsonSerializer = Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
    }

    /**
     * 发起 GET 请求，不带请求选项。
     *
     * @param path 请求路径
     * @return 客户端结果
     */
    public ClientResult get(String path) {
        return get(path, new RequestOptions());
    }

    /**
     * 发起 GET 请求，携带请求选项。
     *
     * @param path    请求路径
     * @param options 请求选项，承载查询参数、请求头与可选的请求体
     * @return 客户端结果
     */
    public ClientResult get(String path, AbstractRequestOptions<?> options) {
        return request(path, HttpRequestMethod.GET, options);
    }

    /**
     * 发起 POST 请求，不带请求选项。
     *
     * @param path 请求路径
     * @return 客户端结果
     */
    public ClientResult post(String path) {
        return post(path, new RequestOptions());
    }

    /**
     * 发起 POST 请求，携带请求选项。
     *
     * @param path    请求路径
     * @param options 请求选项，承载查询参数、请求头与可选的请求体
     * @return 客户端结果
     */
    public ClientResult post(String path, AbstractRequestOptions<?> options) {
        return request(path, HttpRequestMethod.POST, options);
    }

    /**
     * 发起 PUT 请求，不带请求选项。
     *
     * @param path 请求路径
     * @return 客户端结果
     */
    public ClientResult put(String path) {
        return put(path, new RequestOptions());
    }

    /**
     * 发起 PUT 请求，携带请求选项。
     *
     * @param path    请求路径
     * @param options 请求选项，承载查询参数、请求头与可选的请求体
     * @return 客户端结果
     */
    public ClientResult put(String path, AbstractRequestOptions<?> options) {
        return request(path, HttpRequestMethod.PUT, options);
    }

    /**
     * 发起 DELETE 请求，不带请求选项。
     *
     * @param path 请求路径
     * @return 客户端结果
     */
    public ClientResult delete(String path) {
        return delete(path, new RequestOptions());
    }

    /**
     * 发起 DELETE 请求，携带请求选项。
     *
     * @param path    请求路径
     * @param options 请求选项，承载查询参数、请求头与可选的请求体
     * @return 客户端结果
     */
    public ClientResult delete(String path, AbstractRequestOptions<?> options) {
        return request(path, HttpRequestMethod.DELETE, options);
    }

    /**
     * 发起 PATCH 请求，不带请求选项。
     *
     * @param path 请求路径
     * @return 客户端结果
     */
    public ClientResult patch(String path) {
        return patch(path, new RequestOptions());
    }

    /**
     * 发起 PATCH 请求，携带请求选项。
     *
     * @param path    请求路径
     * @param options 请求选项，承载查询参数、请求头与可选的请求体
     * @return 客户端结果
     */
    public ClientResult patch(String path, AbstractRequestOptions<?> options) {
        return request(path, HttpRequestMethod.PATCH, options);
    }

    /**
     * 发起请求，不带请求选项。
     *
     * @param path   请求路径
     * @param method 请求方式
     * @return 客户端结果
     */
    public ClientResult request(String path, HttpRequestMethod method) {
        return request(path, method, new RequestOptions());
    }

    /**
     * 通用请求入口：按请求方式与请求选项发起请求，选项的查询参数、请求头与请求体
     * 经对应装配器并入请求消息。
     *
     * @param path    请求路径
     * @param method  请求方式，不能为 {@code null}
     * @param options 请求选项，不能为 {@code null}；须为已登记装配器的选项类型
     * @return 客户端结果，状态码裁决与响应体解码归调用方
     * @throws NullPointerException     当 {@code path}、{@code method} 或 {@code options} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当选项类型未登记装配器，或选项内容无法由所择装配器承载时抛出
     */
    public ClientResult request(String path, HttpRequestMethod method, AbstractRequestOptions<?> options) {
        return send(method, resolveUrl(path), options);
    }

    /**
     * 拼接请求目标：无 baseUrl 时路径原样返回（须为绝对地址，由引擎校验）；
     * 有 baseUrl 时按前导斜杠补齐拼接。
     */
    private String resolveUrl(String path) {
        Objects.requireNonNull(path, "path must not be null");
        if (baseUrl.isEmpty()) {
            return path;
        }
        return path.charAt(0) == '/' ? baseUrl + path : baseUrl + '/' + path;
    }

    /**
     * 按选项运行时类型择取装配器，装配为请求消息后交由引擎发送：
     * 装配器产出的消息内容为 {@code byte[]} 时原样转交，无请求体时以空字节数组转交，
     * 消息头逐项复制到转交消息。
     */
    private ClientResult send(HttpRequestMethod method, String url, AbstractRequestOptions<?> options) {
        Objects.requireNonNull(options, "options must not be null");
        RequestAssembler assembler = selectAssembler(options);
        HttpRequestMessage<?> assembled =
                assembler.assemble(new RequestTarget(url), method, options, jsonSerializer);
        return new ClientResult(engine.request(asEngineRequest(assembled)), jsonSerializer);
    }

    /**
     * 按选项运行时类型沿父类链路择取装配器：标准选项的子类回落到父类登记的装配器，
     * 整条链路均未登记装配器时拒绝。
     */
    private static RequestAssembler selectAssembler(AbstractRequestOptions<?> options) {
        Class<?> type = options.getClass();
        while (type != null) {
            RequestAssembler assembler = ASSEMBLERS.get(type);
            if (assembler != null) {
                return assembler;
            }
            type = type.getSuperclass();
        }
        throw new IllegalArgumentException(
                "unsupported request options type: " + options.getClass().getName());
    }

    /**
     * 将装配出的请求消息转换为引擎入参形态：请求体为字节数组时沿用原字节，
     * 无请求体时以空字节数组承载，消息头逐项复制。
     */
    private static HttpRequestMessage<byte[]> asEngineRequest(HttpRequestMessage<?> assembled) {
        byte[] body = assembled.content() instanceof byte[] bytes ? bytes : EMPTY_BODY;
        HttpRequestMessage<byte[]> request = new HttpRequestMessage<>(assembled.requestLine(), body);
        assembled.headers().asMap().forEach((name, values) ->
                values.forEach(value -> request.headers().add(name, value)));
        return request;
    }

    /**
     * 归一 baseUrl：{@code null} 或空串按无 baseUrl 处理，非空去全部尾部斜杠。
     */
    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        int end = baseUrl.length();
        while (end > 0 && baseUrl.charAt(end - 1) == '/') {
            end--;
        }
        return baseUrl.substring(0, end);
    }
}
