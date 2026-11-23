package top.turboweb.client.declarative;

import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import top.turboweb.client.core.HttpClientEngine;
import top.turboweb.client.declarative.annotation.CommonHeader;
import top.turboweb.client.declarative.annotation.CommonHeaders;
import top.turboweb.client.declarative.annotation.Namespace;
import top.turboweb.client.declarative.encoder.ContentEncoder;
import top.turboweb.client.declarative.encoder.EncodedContent;
import top.turboweb.client.declarative.parameter.MethodArgument;
import top.turboweb.client.declarative.parameter.PathParams;
import top.turboweb.client.declarative.parameter.QueryParams;
import top.turboweb.client.declarative.result.DefaultReturnValueHandler;
import top.turboweb.http.core.*;
import top.turboweb.http.core.annotation.binder.HeaderParam;
import top.turboweb.http.core.annotation.binder.PathParam;
import top.turboweb.http.core.annotation.binder.QueryParam;
import top.turboweb.http.core.annotation.router.*;
import top.turboweb.serializer.JsonSerializer;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 远程 http 代理配置：定型持有传输引擎、命名空间地址数组与默认地址数组、
 * 自定义内容编码器策略表与默认内容编码器，建造期一次赋值，构建后不可再修改。
 *
 * <p>各命名空间的地址建造期以集合去重，构建时定型为数组持有；映射在建造时
 * 防御性拷贝。调用侧经 {@link #resolve(String)} 取命名空间地址，名称空缺或
 * 空白时回退默认地址数组。代理生成的调用拦截由本配置实例承接：从解析出的
 * 地址数组随机取一作为目标地址，按方法与声明类的请求方式标注解析请求方式与
 * 路径并渲染请求目标，按声明类与方法上的 CommonHeaders 标注及 HeaderParam
 * 标注参数装配请求头（声明类优先级最低，方法次之，参数最高），解析 QueryParam
 * 标注参数为查询参数，按请求头声明的类型选择内容编码器（类型匹配不区分
 * 大小写，优先自定义策略表，未声明或类型为 json 时回退默认编码器）编码请求体，
 * 以地址、目标路径与查询参数拼出完整请求地址装配请求消息交由引擎发送，
 * 响应按方法返回类型承接：String 按响应字符集转为字符串，其余类型以
 * JSON 序列化器反序列化。</p>
 */
public final class RemoteHttpProxy {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(RemoteHttpProxy.class);

    private static final String CONTENT_TYPE = "Content-Type";

    private final HttpClientEngine engine;
    private final JsonSerializer jsonSerializer;
    private final Map<String, HttpAddress[]> namespaces;
    private final HttpAddress[] defaultAddresses;
    private final Map<String, ContentEncoder> customContentEncoders;
    private final ContentEncoder defaultContentEncoder;

    /**
     * 按建造者收集的属性值建立配置：映射在此防御性拷贝，各命名空间与默认的
     * 地址建造期以集合去重，构建时定型为数组；编码器策略表在此防御性拷贝，
     * 默认编码器按建造者取值定型。
     *
     * @param builder 已收集完属性值的建造者
     */
    private RemoteHttpProxy(Builder builder) {
        this.engine = builder.engine;
        this.jsonSerializer = builder.jsonSerializer;
        Map<String, HttpAddress[]> copy = new LinkedHashMap<>();
        builder.namespaces.forEach((name, addresses) ->
                copy.put(name, addresses.toArray(HttpAddress[]::new)));
        this.namespaces = Collections.unmodifiableMap(copy);
        this.defaultAddresses = builder.defaultAddresses.toArray(HttpAddress[]::new);
        this.customContentEncoders =
                Collections.unmodifiableMap(new LinkedHashMap<>(builder.customContentEncoders));
        this.defaultContentEncoder = builder.defaultContentEncoder;
    }

    /**
     * 创建建造者，各属性从缺位状态起步。
     *
     * @return 新建造者
     */
    public static Builder builder() {
        return new Builder();
    }

    /** 传输引擎，建造期定型。 */
    public HttpClientEngine engine() {
        return engine;
    }

    /**
     * JSON 序列化器：响应体反序列化承接，建造期定型。
     *
     * @return JSON 序列化器
     */
    public JsonSerializer jsonSerializer() {
        return jsonSerializer;
    }

    /**
     * 命名空间映射：键为命名空间名，值为该命名空间的地址数组。
     * 返回不可修改视图，映射为建造期定型内容；地址数组即定型内部数组，访问不拷贝。
     *
     * @return 不可修改的命名空间映射
     */
    public Map<String, HttpAddress[]> namespaces() {
        return namespaces;
    }

    /**
     * 默认命名空间的地址数组：调用未指定命名空间名时承接的地址，
     * 建造期定型，即定型内部数组，访问不拷贝。
     *
     * @return 默认命名空间的地址数组
     */
    public HttpAddress[] defaultAddresses() {
        return defaultAddresses;
    }

    /**
     * 自定义内容编码器策略表：键为内容类型 MIME 原文的小写形态，值为承接该
     * 类型的编码器。返回不可修改视图，表为建造期定型内容。
     *
     * @return 不可修改的自定义编码器策略表
     */
    public Map<String, ContentEncoder> customContentEncoders() {
        return customContentEncoders;
    }

    /**
     * 默认内容编码器：请求头未声明类型或声明类型为 json 时承接编码，
     * 建造期定型。
     *
     * @return 默认内容编码器
     */
    public ContentEncoder defaultContentEncoder() {
        return defaultContentEncoder;
    }

    /**
     * 解析命名空间的地址数组：名称空缺或空白时回退默认地址数组，
     * 解析出的命名空间未注册时抛出异常。
     *
     * @param namespace 命名空间名，空缺或空白时取默认地址数组
     * @return 该命名空间的定型地址数组，访问不拷贝
     * @throws IllegalArgumentException 当给定名称的命名空间未注册时抛出
     */
    public HttpAddress[] resolve(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return defaultAddresses;
        }
        HttpAddress[] addresses = namespaces.get(namespace);
        if (addresses == null) {
            throw new IllegalArgumentException("Unknown namespace: " + namespace);
        }
        return addresses;
    }

    /**
     * 解析方法调用的地址数组：优先取方法上的 {@link Namespace} 标注，
     * 其次取声明类上的标注，两级均未标注时回退默认地址数组；
     * 命中的命名空间未注册时抛出异常。
     *
     * @param method         被调方法，不能为 {@code null}
     * @param declaringClass 方法声明类，不能为 {@code null}
     * @return 命中标注对应命名空间的定型地址数组，两级均未标注时为默认地址数组
     * @throws NullPointerException     当 {@code method} 或 {@code declaringClass} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当标注指向的命名空间未注册时抛出
     */
    private HttpAddress[] resolve(Method method, Class<?> declaringClass) {
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(declaringClass, "declaringClass must not be null");
        Namespace namespace = method.getAnnotation(Namespace.class);
        if (namespace == null) {
            namespace = declaringClass.getAnnotation(Namespace.class);
        }
        return resolve(namespace != null ? namespace.value() : null);
    }

    /**
     * 从地址数组随机选择一个地址：数组为空时拒绝，非空时均匀随机取一，
     * 将调用负载摊到命名空间内的各地址上。
     *
     * @param addresses 候选地址数组，不能为空数组
     * @return 选中的地址
     * @throws IllegalStateException 当地址数组为空时抛出
     */
    private HttpAddress selectAddress(HttpAddress[] addresses) {
        if (addresses.length == 0) {
            throw new IllegalStateException("Namespace has no addresses");
        }
        return addresses[ThreadLocalRandom.current().nextInt(addresses.length)];
    }

    /**
     * 装配方法调用的请求头：声明类上的 {@link CommonHeaders} 标注优先级最低，
     * 方法上的 {@link CommonHeaders} 标注次之，{@link HeaderParam} 标注参数最高；
     * 同名头（大小写不敏感）由高优先级层整体替代低优先级层取值，
     * 高优先级层声明为空取值时该头不带取值。
     * 同一层内同名条目的取值按声明顺序并入同一头，取值为 {@code null} 的标注参数
     * 不参与装配。
     *
     * @param method          被调方法，不能为 {@code null}
     * @param declaringClass  方法声明类，不能为 {@code null}
     * @param methodArguments 方法实参数组
     * @return 装配出的头容器，三层均无命中时为空头容器
     */
    private Headers resolveHeaders(Method method, Class<?> declaringClass, MethodArgument[] methodArguments) {
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(declaringClass, "declaringClass must not be null");
        RequestHeaderMerger merger = new RequestHeaderMerger(
                commonHeaders(declaringClass.getAnnotation(CommonHeaders.class)));
        return merger.merge(
                commonHeaders(method.getAnnotation(CommonHeaders.class)),
                headerParams(methodArguments));
    }

    /**
     * 将 {@link CommonHeaders} 标注的条目聚合为头名到多值的映射：同名条目按声明
     * 顺序并入同一头，条目按声明顺序排列；未标注时返回空映射。
     *
     * @param annotation 公共头标注，可为 {@code null}
     * @return 头名到多值的映射
     */
    private static Map<String, String[]> commonHeaders(CommonHeaders annotation) {
        Map<String, String[]> headers = new LinkedHashMap<>();
        if (annotation == null) {
            return headers;
        }
        for (CommonHeader entry : annotation.value()) {
            headerValues(headers, entry.name(), entry.values());
        }
        return headers;
    }

    /**
     * 将 {@link HeaderParam} 标注参数聚合为头名到多值的映射：同名标注参数的取值
     * 按参数顺序并入同一头，取值为 {@code null} 的标注参数不参与聚合。
     *
     * @param methodArguments 方法实参数组
     * @return 头名到多值的映射
     */
    private static Map<String, String[]> headerParams(MethodArgument[] methodArguments) {
        Map<String, String[]> headers = new LinkedHashMap<>();
        for (MethodArgument argument : methodArguments) {
            HeaderParam headerParam = argument.parameter().getAnnotation(HeaderParam.class);
            if (headerParam != null && argument.argument() != null) {
                headerValues(headers, headerParam.value(),
                        new String[]{String.valueOf(argument.argument())});
            }
        }
        return headers;
    }

    /**
     * 把头名与取值并入映射：已有同名头（大小写不敏感）时取值按顺序追加，
     * 无同名头时按入参原文新建条目。
     */
    private static void headerValues(Map<String, String[]> headers, String name, String[] values) {
        for (Map.Entry<String, String[]> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                entry.setValue(concat(entry.getValue(), values));
                return;
            }
        }
        headers.put(name, values.clone());
    }

    /**
     * 拼接两段取值数组。
     */
    private static String[] concat(String[] first, String[] second) {
        String[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    /**
     * 解析方法调用的查询参数：取 {@link QueryParam} 标注参数按标注名装配为
     * 查询参数，同名标注参数以后出现实参的取值覆盖先出现者，每个参数名只保留
     * 一份取值，条目按标注名首现顺序排列；取值为 {@code null} 的标注参数不参与装配。
     *
     * @param methodArguments 方法实参数组
     * @return 解析出的查询参数
     */
    private QueryParams resolveQueryParams(MethodArgument[] methodArguments) {
        Map<String, String> values = new LinkedHashMap<>();
        for (MethodArgument argument : methodArguments) {
            QueryParam queryParam = argument.parameter().getAnnotation(QueryParam.class);
            if (queryParam != null && argument.argument() != null) {
                values.put(queryParam.value(), String.valueOf(argument.argument()));
            }
        }
        QueryParams.Builder params = QueryParams.builder();
        values.forEach(params::add);
        return params.build();
    }

    /**
     * 按请求头声明的类型选择内容编码器：请求头未声明 Content-Type 时取默认
     * 编码器；已声明时以声明的 MIME 类型优先匹配自定义策略表，未命中且类型为
     * json 时回退默认编码器，其余类型无承接编码器时拒绝。
     * 头名匹配按头容器口径不区分大小写，MIME 类型匹配不区分大小写。
     *
     * @param headers 装配出的请求头容器
     * @return 选中的内容编码器
     * @throws IllegalStateException 当声明类型无法解析或无承接编码器时抛出
     */
    private ContentEncoder resolveEncoder(Headers headers) {
        String declared = headers.get(CONTENT_TYPE);
        if (declared == null || declared.isBlank()) {
            return defaultContentEncoder;
        }
        ContentType contentType = ContentType.parse(declared);
        if (contentType == null) {
            throw new IllegalStateException("Invalid content type header: " + declared);
        }
        String mimeType = contentType.getMimeType();
        ContentEncoder custom = customContentEncoders.get(mimeType.toLowerCase(Locale.ROOT));
        if (custom != null) {
            return custom;
        }
        if (mimeType.equalsIgnoreCase(ContentType.APPLICATION_JSON.getMimeType())) {
            return defaultContentEncoder;
        }
        throw new IllegalStateException("No content encoder for content type: " + mimeType);
    }

    /**
     * 解析方法调用的请求目标：声明类 Route 标注的基础路径与方法路由绑定的
     * 路径合并为完整路径并建立 {@link RequestTargetPattern}，
     * 取 {@link PathParam} 标注参数装配路径参数后渲染出请求目标；
     * 取值为 {@code null} 的标注参数不参与装配，对应占位段渲染时按缺取值拒绝。
     *
     * @param route           方法路由绑定的路径
     * @param declaringClass  方法声明类
     * @param methodArguments 方法实参数组
     * @return 渲染出的请求目标
     * @throws IllegalArgumentException 当合并路径为空或含非法形态，
     *         或占位段无对应路径参数取值时抛出
     */
    private RequestTarget resolveTarget(HttpRoute route, Class<?> declaringClass, MethodArgument[] methodArguments) {
        String path = mergePath(basePath(declaringClass), route.path());
        RequestTargetPattern pattern = new RequestTargetPattern(path);
        PathParams.Builder params = PathParams.builder();
        for (MethodArgument argument : methodArguments) {
            PathParam pathParam = argument.parameter().getAnnotation(PathParam.class);
            if (pathParam != null && argument.argument() != null) {
                params.add(pathParam.value(), String.valueOf(argument.argument()));
            }
        }
        return pattern.toRequestTarget(params.build());
    }

    /**
     * 取声明类 Route 标注的基础路径，未标注时按无基础路径处理。
     */
    private static String basePath(Class<?> declaringClass) {
        Route route = declaringClass.getAnnotation(Route.class);
        return route != null ? route.value() : "";
    }

    /**
     * 解析方法上的请求方式标注：方法必须恰带一个请求方式标注，
     * 缺少或带有多个均拒绝；解析出请求方式与标注路径定型为路由绑定。
     *
     * @param method 被调方法
     * @return 请求方式与标注路径的路由绑定
     * @throws IllegalArgumentException 当方法缺少或带有多个请求方式标注时抛出
     */
    private static HttpRoute resolveRoute(Method method) {
        HttpRequestMethod requestMethod = null;
        String path = null;
        int count = 0;
        if (method.isAnnotationPresent(Get.class)) {
            count++;
            requestMethod = HttpRequestMethod.GET;
            path = method.getAnnotation(Get.class).value();
        }
        if (method.isAnnotationPresent(Post.class)) {
            count++;
            requestMethod = HttpRequestMethod.POST;
            path = method.getAnnotation(Post.class).value();
        }
        if (method.isAnnotationPresent(Put.class)) {
            count++;
            requestMethod = HttpRequestMethod.PUT;
            path = method.getAnnotation(Put.class).value();
        }
        if (method.isAnnotationPresent(Delete.class)) {
            count++;
            requestMethod = HttpRequestMethod.DELETE;
            path = method.getAnnotation(Delete.class).value();
        }
        if (method.isAnnotationPresent(Patch.class)) {
            count++;
            requestMethod = HttpRequestMethod.PATCH;
            path = method.getAnnotation(Patch.class).value();
        }
        if (count != 1) {
            throw new IllegalArgumentException(
                    "Method must carry exactly one request method annotation: " + method);
        }
        return new HttpRoute(requestMethod, path);
    }

    /**
     * 合并基础路径与方法路径并规整：两侧剥除首尾斜杠与空白后以斜杠衔接，
     * 结果以斜杠开头；两侧均提不出路径段或合并后出现连续斜杠时拒绝。
     *
     * @param basePath  基础路径，可以为空
     * @param methodPath 方法路径，可以为空
     * @return 规整后的完整路径
     * @throws IllegalArgumentException 当两侧均提不出路径段或出现连续斜杠时抛出
     */
    private static String mergePath(String basePath, String methodPath) {
        String base = stripSlashes(basePath);
        String method = stripSlashes(methodPath);
        if (base.isEmpty() && method.isEmpty()) {
            throw new IllegalArgumentException("Target path must not be empty");
        }
        String path = base.isEmpty() ? method : method.isEmpty() ? base : base + "/" + method;
        if (path.contains("//")) {
            throw new IllegalArgumentException(
                    "Target path must not contain consecutive slashes: " + basePath + " + " + methodPath);
        }
        return "/" + path;
    }

    /**
     * 剥除路径两侧的斜杠与首尾空白，空值按空串处理。
     */
    private static String stripSlashes(String path) {
        if (path == null) {
            return "";
        }
        String trimmed = path.trim();
        int start = 0;
        int end = trimmed.length();
        while (start < end && trimmed.charAt(start) == '/') {
            start++;
        }
        while (end > start && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(start, end);
    }

    /**
     * 将调用实参与方法参数元信息按位配对为方法实参数组。
     *
     * @param method 被调方法
     * @param args   调用实参数组
     * @return 按位配对的方法实参数组
     * @throws IllegalStateException 当实参数组与参数个数不一致时抛出
     */
    private static MethodArgument[] pairArguments(Method method, Object[] args) {
        Parameter[] parameters = method.getParameters();
        if (parameters.length != args.length) {
            throw new IllegalStateException("Argument count mismatch for method: " + method);
        }
        MethodArgument[] methodArguments = new MethodArgument[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            methodArguments[i] = new MethodArgument(parameters[i], args[i]);
        }
        return methodArguments;
    }

    /**
     * 装配请求消息并交由引擎发送：地址、请求目标与查询参数拼出完整请求地址，
     * 编码出的请求体填入消息，装配出的请求头转入消息头容器保持同名多值顺序，
     * 请求头未声明 Content-Type 时以编码结果携带的完整内容类型补上。
     *
     * @param address     选中的目标地址
     * @param method      请求方式
     * @param target      渲染出的请求目标
     * @param queryParams 解析出的查询参数
     * @param headers     装配出的请求头容器
     * @param encoded     编码出的请求体内容
     * @return 引擎返回的响应消息
     */
    private ByteResponseMessage send(HttpAddress address, HttpRequestMethod method, RequestTarget target,
            QueryParams queryParams, Headers headers, EncodedContent encoded) {
        HttpRequestMessage<byte[]> message = new HttpRequestMessage<>(
                new RequestLine(method, new RequestTarget(requestUrl(address, target, queryParams))),
                encoded.body());
        Headers messageHeaders = message.headers();
        for (Map.Entry<String, List<String>> entry : headers.asMap().entrySet()) {
            for (String value : entry.getValue()) {
                messageHeaders.add(entry.getKey(), value);
            }
        }
        if (headers.get(CONTENT_TYPE) == null) {
            messageHeaders.set(CONTENT_TYPE, encoded.contentType().toString());
        }
        return engine.request(message);
    }

    /**
     * 拼出完整请求地址：地址串衔接渲染出的请求目标路径，
     * 查询参数非空时以查询段形式拼接在目标之后。
     *
     * @param address     目标地址
     * @param target      渲染出的请求目标
     * @param queryParams 解析出的查询参数
     * @return 完整请求地址
     */
    private static String requestUrl(HttpAddress address, RequestTarget target, QueryParams queryParams) {
        StringBuilder url = new StringBuilder(address.string()).append(target.raw());
        String query = renderQuery(queryParams);
        if (!query.isEmpty()) {
            url.append('?').append(query);
        }
        return url.toString();
    }

    /**
     * 渲染查询段：条目按参数名首现顺序排列，同名参数的取值逐条渲染，
     * 名称与取值按 UTF-8 百分号转义，条目间以 {@code &} 衔接。
     */
    private static String renderQuery(QueryParams queryParams) {
        StringBuilder query = new StringBuilder();
        for (String name : queryParams.names()) {
            for (String value : queryParams.values(name)) {
                if (!query.isEmpty()) {
                    query.append('&');
                }
                query.append(URLEncoder.encode(name, StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
            }
        }
        return query.toString();
    }

    /**
     * 按方法返回类型承接响应：void 返回 {@code null}；String 按响应字符集
     * （响应头未声明时 UTF-8）将响应体转为字符串；其余类型按同一解码后的
     * 响应体字符串以 JSON 序列化器反序列化，响应体为空时返回 {@code null}。
     *
     * @param method   被调方法
     * @param response 引擎返回的响应消息
     * @return 承接出的返回值
     */
    private Object decodeResponse(Method method, ByteResponseMessage response) {
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class) {
            return null;
        }
        byte[] body = response.content();
        if (body == null || body.length == 0) {
            return null;
        }
        String text = new String(body, DefaultReturnValueHandler.responseCharset(response));
        if (returnType == String.class) {
            return text;
        }
        return jsonSerializer.jsonToBean(text, returnType);
    }

    /**
     * 代理调用的拦截入口：经 {@link #resolve(Method, Class)} 解析命名空间地址数组
     * 并随机取一作为目标地址，经 {@link #resolveRoute(Method)} 解析请求方式与路径，
     * 经 {@link #resolveTarget(HttpRoute, Class, MethodArgument[])} 渲染请求目标，
     * 经 {@link #resolveHeaders(Method, Class, MethodArgument[])} 装配请求头，
     * 经 {@link #resolveQueryParams(MethodArgument[])} 解析查询参数，
     * 经 {@link #resolveEncoder(Headers)} 按请求头声明类型选择内容编码器编码请求体，
     * 装配请求消息交由引擎发送后经 {@link #decodeResponse(Method, ByteResponseMessage)}
     * 按方法返回类型承接响应。
     *
     * @param method 被调方法
     * @param args   调用实参数组
     * @return String 返回按响应字符集解码的字符串，其余返回类型以 JSON 反序列化，
     *         void 与空响应体返回 {@code null}
     */
    @RuntimeType
    public Object intercept(@Origin Method method, @AllArguments Object[] args) {
        HttpAddress address = selectAddress(resolve(method, method.getDeclaringClass()));
        MethodArgument[] methodArguments = pairArguments(method, args);
        HttpRoute route = resolveRoute(method);
        RequestTarget target = resolveTarget(route, method.getDeclaringClass(), methodArguments);
        Headers headers = resolveHeaders(method, method.getDeclaringClass(), methodArguments);
        QueryParams queryParams = resolveQueryParams(methodArguments);
        ContentEncoder encoder = resolveEncoder(headers);
        EncodedContent encoded = encoder.encode(methodArguments);
        log.debug("Remote port method invoked: {}#{}, address: {}, target: {}, headers: {}, queryParams: {}, encoder: {}, arguments: {}",
                method.getDeclaringClass().getName(), method.getName(),
                address.string(), target.raw(), headers.asMap(), queryParams.names(),
                encoder.supportedContentType(), Arrays.toString(args));
        ByteResponseMessage response = send(address, route.method(), target, queryParams, headers, encoded);
        return decodeResponse(method, response);
    }

    /**
     * 方法路由绑定：请求方式标注解析出的请求方式与路径二元组，拦截期一次解析定型。
     */
    private record HttpRoute(HttpRequestMethod method, String path) {
    }

    /**
     * {@link RemoteHttpProxy} 的建造者：引擎、JSON 序列化器、命名空间地址与
     * 默认地址各一个配置口，同名命名空间重复进料时地址并入同一集合去重，
     * 构建时定型为地址数组配置；内容编码器提供自定义策略表进料与默认编码器
     * 设置两个配置口。
     */
    public static final class Builder {

        private HttpClientEngine engine;
        private JsonSerializer jsonSerializer;
        private final Map<String, Set<HttpAddress>> namespaces = new LinkedHashMap<>();
        private final Set<HttpAddress> defaultAddresses = new LinkedHashSet<>();
        private final Map<String, ContentEncoder> customContentEncoders = new LinkedHashMap<>();
        private ContentEncoder defaultContentEncoder;

        private Builder() {
        }

        /**
         * 设置传输引擎，必须提供。
         *
         * @param engine 传输引擎，不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException 当 {@code engine} 为 {@code null} 时抛出
         */
        public Builder engine(HttpClientEngine engine) {
            this.engine = Objects.requireNonNull(engine, "engine must not be null");
            return this;
        }

        /**
         * 设置 JSON 序列化器，承担响应体反序列化，必须提供。
         *
         * @param jsonSerializer JSON 序列化器，不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException 当 {@code jsonSerializer} 为 {@code null} 时抛出
         */
        public Builder jsonSerializer(JsonSerializer jsonSerializer) {
            this.jsonSerializer =
                    Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
            return this;
        }

        /**
         * 进料一个命名空间的地址集合：地址并入该命名空间的集合，同名命名空间
         * 重复进料时并入同一集合，地址按集合口径去重。
         *
         * @param name      命名空间名，不能为 {@code null} 与空白
         * @param addresses 该命名空间的地址，不能为 {@code null}，元素也不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException    当 {@code name}、{@code addresses} 或任一元素为 {@code null} 时抛出
         * @throws IllegalArgumentException 当 {@code name} 为空白时抛出
         */
        public Builder namespace(String name, HttpAddress... addresses) {
            Objects.requireNonNull(name, "namespace name must not be null");
            if (name.isBlank()) {
                throw new IllegalArgumentException("namespace name must not be blank");
            }
            Objects.requireNonNull(addresses, "namespace addresses must not be null");
            Set<HttpAddress> set = namespaces.computeIfAbsent(name, key -> new LinkedHashSet<>());
            for (HttpAddress address : addresses) {
                Objects.requireNonNull(address, "namespace address must not be null");
                set.add(address);
            }
            return this;
        }

        /**
         * 进料默认命名空间的地址集合：调用未指定命名空间名时承接这些地址，
         * 地址并入默认集合去重，构建时校验默认集合非空。
         *
         * @param addresses 默认命名空间的地址，不能为 {@code null}，元素也不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException 当 {@code addresses} 或任一元素为 {@code null} 时抛出
         */
        public Builder defaultAddresses(HttpAddress... addresses) {
            Objects.requireNonNull(addresses, "default addresses must not be null");
            for (HttpAddress address : addresses) {
                Objects.requireNonNull(address, "default address must not be null");
                defaultAddresses.add(address);
            }
            return this;
        }

        /**
         * 进料一个自定义内容编码器：按给定内容类型登记进策略表，同名内容类型
         * 重复进料时后进料的覆盖先进料的；内容类型进料时定型为小写形态，
         * 匹配按小写形态进行。
         *
         * @param contentType 承接的内容类型 MIME，不能为 {@code null} 与空白
         * @param encoder     内容编码器，不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException    当 {@code contentType} 或 {@code encoder} 为 {@code null} 时抛出
         * @throws IllegalArgumentException 当 {@code contentType} 为空白时抛出
         */
        public Builder customContentEncoder(String contentType, ContentEncoder encoder) {
            Objects.requireNonNull(contentType, "content type must not be null");
            if (contentType.isBlank()) {
                throw new IllegalArgumentException("content type must not be blank");
            }
            Objects.requireNonNull(encoder, "content encoder must not be null");
            customContentEncoders.put(contentType.trim().toLowerCase(Locale.ROOT), encoder);
            return this;
        }

        /**
         * 设置默认内容编码器：请求头未声明类型或声明类型为 json 时承接编码。
         *
         * @param encoder 默认内容编码器，不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException 当 {@code encoder} 为 {@code null} 时抛出
         */
        public Builder defaultContentEncoder(ContentEncoder encoder) {
            this.defaultContentEncoder =
                    Objects.requireNonNull(encoder, "default content encoder must not be null");
            return this;
        }

        /**
         * 构建不可变的配置对象：引擎、JSON 序列化器与默认内容编码器必须已设置，
         * 默认命名空间必须已进料地址。
         *
         * @return 远程 http 代理配置
         * @throws NullPointerException    当引擎、JSON 序列化器或默认内容编码器未设置时抛出
         * @throws IllegalArgumentException 当默认命名空间未进料地址时抛出
         */
        public RemoteHttpProxy build() {
            Objects.requireNonNull(engine, "engine must not be null");
            Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
            if (defaultAddresses.isEmpty()) {
                throw new IllegalArgumentException("default addresses must not be empty");
            }
            Objects.requireNonNull(defaultContentEncoder, "default content encoder must not be null");
            return new RemoteHttpProxy(this);
        }
    }
}
