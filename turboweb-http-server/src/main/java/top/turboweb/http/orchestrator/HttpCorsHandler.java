package top.turboweb.http.orchestrator;

import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.http.core.message.HttpResponseMessage;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * CORS 响应头处理器：按 {@link HttpCorsConfig} 为响应消息写入 Fetch 规范认可的 CORS 响应头。
 * <p>
 * 请求没有 Origin 头（非跨域请求）或来源未通过白名单时不写任何 CORS 头；开启凭证时
 * 来源为字面星号属规范禁止的组合，同样整体跳过。来源通过后回声实际来源并写
 * Vary: Origin，允许凭证时另写凭证许可头。
 * </p>
 * <p>
 * 预检请求（OPTIONS 且带 Access-Control-Request-Method）写允许方法、允许请求头与
 * 预检缓存时长：方法、请求头配置为通配时回显请求中的实际值（逐项过滤非法 token
 * 与字面星号），否则写配置列表；另写 Vary 覆盖两个预检请求头。非预检响应不写这三个
 * 头，只写可暴露响应头——配置为通配且未开启凭证时写星号，否则写具体列表。
 * </p>
 * <p>
 * 头装配同步失败只记告警并放弃本轮写入，响应按无 CORS 头继续写出，不向调用方抛出。
 * 实例不可变，可在任意线程调用。
 * </p>
 */
public final class HttpCorsHandler {

    /** 头装配失败记录器，走 netty 标准日志通道。 */
    private static final InternalLogger log = InternalLoggerFactory.getInstance(HttpCorsHandler.class);

    /** CORS 不可变配置，来源放行与各响应头取值的判定依据。 */
    private final HttpCorsConfig corsConfig;

    /**
     * 以 CORS 配置建立处理器，配置原样持有，不在构造期复制。
     *
     * @param corsConfig CORS 配置，不能为 null
     * @throws NullPointerException 当 {@code corsConfig} 为 {@code null} 时抛出
     */
    public HttpCorsHandler(HttpCorsConfig corsConfig) {
        this.corsConfig = Objects.requireNonNull(corsConfig, "cors config must not be null");
    }

    /**
     * 为响应消息写入 CORS 响应头。
     * <p>
     * 入参为请求侧的取值快照而非请求对象：来源、预检方法与预检请求头由调用方在
     * 请求有效期内读出后传入，本方法不触碰底层请求，与请求的引用计数无关。
     * 装配过程同步抛出的异常只记告警，消息头保持已写入的部分，调用方照常写出响应。
     * </p>
     *
     * @param method           请求方法名，用于判定预检请求
     * @param origin           请求来源头取值，可为 null 或空串
     * @param requestedMethod  预检请求的方法头取值，可为 null
     * @param requestedHeaders 预检请求的请求头列表取值，可为 null
     * @param message          响应消息，CORS 头直接写入其消息头实体
     * @throws NullPointerException 当 {@code message} 为 {@code null} 时抛出
     */
    public void handle(String method, String origin, String requestedMethod,
                       String requestedHeaders, HttpResponseMessage<?> message) {
        Objects.requireNonNull(message, "message must not be null");
        try {
            writeHeaders(method, origin, requestedMethod, requestedHeaders, message);
        } catch (Throwable corsFailure) {
            // CORS 头装配失败不阻断写出：只记账，响应按无 CORS 头降级写出
            log.warn("CORS header assembly failed, response written without CORS headers", corsFailure);
        }
    }

    /**
     * 按来源放行与预检判定写出 CORS 头：非跨域或来源不放行时整体不写；
     * 放行后写允许来源与对应的 Vary，再按预检与实际响应分叉写其余头。
     */
    private void writeHeaders(String method, String origin, String requestedMethod,
                              String requestedHeaders, HttpResponseMessage<?> message) {
        if (origin == null || origin.isEmpty()) {
            return;
        }
        if (corsConfig.isAllowCredentials() && "*".equals(origin)) {
            return;
        }
        if (!corsConfig.isAllowedOrigin(origin)) {
            return;
        }
        message.headers().set("Access-Control-Allow-Origin", origin);
        message.headers().add("Vary", "Origin");
        if (corsConfig.isAllowCredentials()) {
            message.headers().set("Access-Control-Allow-Credentials", "true");
        }
        if (isPreflight(method, requestedMethod)) {
            writePreflightHeaders(requestedMethod, requestedHeaders, message);
        } else {
            writeExposeHeaders(message);
        }
    }

    /**
     * 判定请求是否为 Fetch 规范定义的 CORS 预检请求：方法为 OPTIONS 且携带
     * Access-Control-Request-Method，方法名比较不区分大小写。预检头写出分叉按本判定；
     * 调用方亦可用它区分预检与其他 OPTIONS 请求。
     *
     * @param method          请求方法名，可为 null
     * @param requestedMethod 预检请求的方法头取值，可为 null
     * @return 是预检请求时返回 true
     */
    public static boolean isPreflight(String method, String requestedMethod) {
        return "OPTIONS".equalsIgnoreCase(method) && requestedMethod != null;
    }

    /** 写出预检响应头：允许方法、允许请求头与预检缓存时长。 */
    private void writePreflightHeaders(String requestedMethod, String requestedHeaders,
                                       HttpResponseMessage<?> message) {
        String allowMethods = corsConfig.isAnyMethod()
                ? echoRequestedMethod(requestedMethod)
                : joinTokens(corsConfig.getAllowedMethods());
        if (allowMethods != null) {
            message.headers().set("Access-Control-Allow-Methods", allowMethods);
        }
        String allowHeaders = corsConfig.isAnyHeader()
                ? echoRequestedHeaders(requestedHeaders)
                : joinTokens(corsConfig.getAllowedHeaders());
        if (allowHeaders != null) {
            message.headers().set("Access-Control-Allow-Headers", allowHeaders);
        }
        message.headers().set("Access-Control-Max-Age", String.valueOf(corsConfig.getMaxAge()));
        message.headers().add("Vary", "Access-Control-Request-Method");
        message.headers().add("Vary", "Access-Control-Request-Headers");
    }

    /** 写出实际响应头：可暴露响应头；配置为空时不写。 */
    private void writeExposeHeaders(HttpResponseMessage<?> message) {
        List<String> exposedHeaders = corsConfig.getExposedHeaders();
        if (exposedHeaders.isEmpty()) {
            return;
        }
        message.headers().set("Access-Control-Expose-Headers",
                exposedHeaders.contains("*") ? "*" : String.join(",", exposedHeaders));
    }

    /** 回显预检请求的方法：调用方保证非 null，trim 后必须是合法 token 且不是字面星号，否则返回 null。 */
    private static String echoRequestedMethod(String requestedMethod) {
        String method = requestedMethod.trim();
        return HttpCorsConfig.isToken(method) && !"*".equals(method) ? method : null;
    }

    /**
     * 回显预检请求的请求头：按逗号拆分、逐个 trim，丢弃非法 token 与字面星号并去重；
     * 过滤后为空返回 null 不写该头。
     */
    private static String echoRequestedHeaders(String requestedHeaders) {
        if (requestedHeaders == null) {
            return null;
        }
        String headers = Arrays.stream(requestedHeaders.split(","))
                .map(String::trim)
                .filter(value -> HttpCorsConfig.isToken(value) && !"*".equals(value))
                .distinct()
                .collect(Collectors.joining(","));
        return headers.isEmpty() ? null : headers;
    }

    /** 逗号 join 配置列表；空列表返回 null 不写该头。 */
    private static String joinTokens(List<String> values) {
        return values.isEmpty() ? null : String.join(",", values);
    }
}