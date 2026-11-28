package top.turboweb.http.orchestrator;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.MicroTaskExecutor.FinallyType;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.http.connection.HttpConnection;
import top.turboweb.http.connection.SequencedDataChunk;
import top.turboweb.http.connection.SequencedHttpConnection;
import top.turboweb.http.context.HttpContext;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.*;
import top.turboweb.http.exception.RouteHandlerException;
import top.turboweb.http.exception.RouteHandlerException.ErrorCode;
import top.turboweb.http.middleware.Middleware;
import top.turboweb.http.middleware.NoopMiddleware;
import top.turboweb.http.orchestrator.parser.HttpContentParser;
import top.turboweb.http.orchestrator.parser.HttpContentParserManager;
import top.turboweb.http.orchestrator.writer.MessageWriteHandler;
import top.turboweb.http.orchestrator.writer.ResponseMessageWriter;
import top.turboweb.http.orchestrator.writer.WriteHandlerSubscribe;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.session.BackHoleSessionManager;
import top.turboweb.http.session.SessionManager;
import top.turboweb.http.testkit.Requests;
import top.turboweb.http.testkit.Stubs;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.server.runtime.ResourceManager;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link RequestOrchestrator} 的行为锚：建造者装配九组件（中间件、资源管理器、
 * 响应消息写出器、结果转化处理器管理器、cors 配置、异常处理器管理器、
 * 会话管理器持有者、缺省字符集、请求体内容解析器管理器）的构造契约——
 * 配置方法 null 入参即时拒收、缺配在 build 时拒收且消息指名组件、
 * 九件齐配构建成功且重复 build 产物互不相同；
 * CORS 来源处理流程的响应头写出契约；以及消费流程契约——
 * 入口参数判空、中间件结果转化写出与请求释放、挂载的响应元信息不回填响应、
 * OPTIONS 预检空 200 不进链、未注册异常落 500 兜底页、路由未匹配落 404 页、
 * 注册处理器返回值透传写出、异常响应同样带 CORS 头、
 * CORS 头装配失败按无 CORS 头降级写出而不阻断写出、提交被拒写出 429 并释放请求、
 * 会话缺失与线程创建失败同样在异常抛出前释放请求；
 * 另锚请求日志文案的格式化契约——耗时按阈值分毫秒与微秒两档、写出状态措辞。
 */
class RequestOrchestratorTest {

    /** 内置解析器构成的内容解析器管理器（UTF-8 缺省字符集、无自定义解析器）。 */
    private static HttpContentParserManager contentParserManager() {
        return new HttpContentParserManager(StandardCharsets.UTF_8, List.of());
    }

    /** 测试资源管理器：以内置空间登记给定微任务执行器与同步卸载执行器，供编排器与写出器管理器按名获取。 */
    private static ResourceManager testResourceManager(MicroTaskExecutor executor) {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.MICRO_TASK_EXECUTOR, executor);
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, Stubs.directExecutor());
        return new ResourceManager.Builder().build(builtins);
    }

    /** 测试资源管理器：以内置空间只登记同步卸载执行器，供响应写出器管理器按名获取。 */
    private static ResourceManager writerResourceManager() {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, Stubs.directExecutor());
        return new ResourceManager.Builder().build(builtins);
    }

    /** 按指定 cors 配置装配九组件齐备的编排器（空链头、空异常处理器表）。 */
    private static RequestOrchestrator orchestratorWith(HttpCorsConfig corsConfig) {
        return RequestOrchestrator.builder()
                .middleware(new NoopMiddleware())
                .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("test-orchestrator")))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(corsConfig)
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(contentParserManager())
                .build();
    }

    /** 按指定链头与异常处理器装配九组件齐备的编排器（默认通配 cors、非受限虚拟线程资源）。 */
    private static RequestOrchestrator flowOrchestrator(Middleware chain, ExceptionHandlerManager handlers) {
        return flowOrchestrator(chain, handlers, VirtualThreadMicroTaskExecutor.ofUnlimited("test-orchestrator"));
    }

    /** 按指定链头、异常处理器与虚拟线程资源装配九组件齐备的编排器。 */
    private static RequestOrchestrator flowOrchestrator(Middleware chain, ExceptionHandlerManager handlers,
                                                         VirtualThreadMicroTaskExecutor resource) {
        return RequestOrchestrator.builder()
                .middleware(chain)
                .resourceManager(testResourceManager(resource))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(handlers)
                .sessionManagerHolder(() -> new BackHoleSessionManager())                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(contentParserManager())
                .build();
    }

    /** 创建指定方法与 Origin 的根路径请求；origin 为 null 表示不带 Origin 头。 */
    private static FullHttpRequest requestWith(HttpMethod method, String origin) {
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, "/");
        if (origin != null) {
            request.headers().set("Origin", origin);
        }
        return request;
    }

    /** 创建带 Origin 头的 GET 请求；origin 为 null 表示不带该头。 */
    private static FullHttpRequest requestWithOrigin(String origin) {
        return requestWith(HttpMethod.GET, origin);
    }

    /**
     * 创建跨域预检请求：OPTIONS 携带 Origin 与 Access-Control-Request-Method，
     * requestedHeaders 非 null 时一并携带 Access-Control-Request-Headers。
     */
    private static FullHttpRequest preflightRequest(String origin, String requestedMethod, String requestedHeaders) {
        FullHttpRequest request = requestWith(HttpMethod.OPTIONS, origin);
        if (requestedMethod != null) {
            request.headers().set("Access-Control-Request-Method", requestedMethod);
        }
        if (requestedHeaders != null) {
            request.headers().set("Access-Control-Request-Headers", requestedHeaders);
        }
        return request;
    }

    /** 构建空正文 200 字节响应消息：携带 text/html 内容类型以满足写出门禁。 */
    private static ByteResponseMessage newResponse() {
        ByteResponseMessage message = new ByteResponseMessage(StatusLine.OK, new byte[0]);
        message.headers().set("Content-Type", "text/html;charset=UTF-8");
        return message;
    }

    /** 读出写出的响应首部：出站首块为封章信使，内层承载状态行与头域。 */
    private static HttpResponse readHead(EmbeddedChannel channel) {
        SequencedDataChunk chunk = assertInstanceOf(SequencedDataChunk.class, channel.readOutbound(), "出站首块为封章信使");
        return assertInstanceOf(HttpResponse.class, chunk.message(), "封章信使内层为响应首部");
    }

    /** 读出写出的响应体字节：解开封章后内容块依次拼接，空正文时返回空数组；结束标记为共享单例不释放。 */
    private static byte[] readBody(EmbeddedChannel channel) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Object out;
        while ((out = channel.readOutbound()) != null) {
            if (out instanceof SequencedDataChunk chunk) {
                out = chunk.message();
            }
            if (out instanceof LastHttpContent) {
                // 结束标记为共享单例，不释放
                break;
            }
            if (out instanceof DefaultHttpContent content) {
                byte[] chunk = new byte[content.content().readableBytes()];
                content.content().readBytes(chunk);
                body.writeBytes(chunk);
                content.release();
            }
        }
        return body.toByteArray();
    }

    /** 读尽并清理出站：解开封章后内容块释放，响应首部与结束标记不释放（结束标记为共享单例）。 */
    private static void drainOutbound(EmbeddedChannel channel) {
        Object out;
        while ((out = channel.readOutbound()) != null) {
            if (out instanceof SequencedDataChunk chunk) {
                out = chunk.message();
            }
            if (out instanceof LastHttpContent) {
                // 结束标记为共享单例，不释放
                continue;
            }
            if (out instanceof DefaultHttpContent content) {
                content.release();
            }
        }
    }

    @Test
    void nullComponentRejectedAtSetter() {
        RequestOrchestrator.Builder builder = RequestOrchestrator.builder();

        NullPointerException e1 = assertThrows(NullPointerException.class, () -> builder.middleware(null));
        assertEquals("middleware must not be null", e1.getMessage());
        NullPointerException e2 = assertThrows(NullPointerException.class, () -> builder.resourceManager(null));
        assertEquals("resource manager must not be null", e2.getMessage());
        NullPointerException e3 = assertThrows(NullPointerException.class, () -> builder.responseMessageWriter(null));
        assertEquals("response message writer must not be null", e3.getMessage());
        NullPointerException e4 = assertThrows(NullPointerException.class, () -> builder.resultToMessageHandler(null));
        assertEquals("result to message handler must not be null", e4.getMessage());
        NullPointerException e5 = assertThrows(NullPointerException.class, () -> builder.corsConfig(null));
        assertEquals("cors config must not be null", e5.getMessage());
        NullPointerException e6 = assertThrows(NullPointerException.class, () -> builder.exceptionHandlerManager(null));
        assertEquals("exception handler manager must not be null", e6.getMessage());
        NullPointerException e7 = assertThrows(NullPointerException.class, () -> builder.sessionManagerHolder(null));
        assertEquals("session manager holder must not be null", e7.getMessage());
        NullPointerException e8 = assertThrows(NullPointerException.class, () -> builder.defaultCharset(null));
        assertEquals("default charset must not be null", e8.getMessage());
        NullPointerException e9 = assertThrows(NullPointerException.class, () -> builder.contentParserManager(null));
        assertEquals("content parser manager must not be null", e9.getMessage());
    }

    @Test
    void missingComponentRejectedAtBuild() {
        // 每次缺配一件，build 必须指名缺失组件拒收（校验按装配次序短路，先缺先报）
        NullPointerException e1 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                        .build());
        assertEquals("middleware must not be null", e1.getMessage());

        NullPointerException e2 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                        .build());
        assertEquals("resource manager must not be null", e2.getMessage());

        NullPointerException e3 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                        .build());
        assertEquals("response message writer must not be null", e3.getMessage());

        NullPointerException e4 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                        .build());
        assertEquals("result to message handler must not be null", e4.getMessage());

        NullPointerException e5 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .build());
        assertEquals("cors config must not be null", e5.getMessage());

        NullPointerException e6 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .build());
        assertEquals("exception handler manager must not be null", e6.getMessage());

        NullPointerException e7 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))                        .build());
        assertEquals("session manager holder must not be null", e7.getMessage());

        NullPointerException e8 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                        .sessionManagerHolder(() -> new BackHoleSessionManager())                        .build());
        assertEquals("default charset must not be null", e8.getMessage());

        NullPointerException e9 = assertThrows(NullPointerException.class,
                () -> RequestOrchestrator.builder()
                        .middleware(new NoopMiddleware())
                        .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                        .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                        .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                        .corsConfig(HttpCorsConfig.builder().build())
                        .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                        .sessionManagerHolder(() -> new BackHoleSessionManager())                        .defaultCharset(StandardCharsets.UTF_8)
                        .build());
        assertEquals("content parser manager must not be null", e9.getMessage(),
                "内容解析器管理器同为必配组件，缺配同样指名拒收");
    }

    @Test
    void fullComponentsBuildAndRepeatedBuildIndependent() {
        RequestOrchestrator.Builder builder = RequestOrchestrator.builder()
                .middleware(new NoopMiddleware())
                .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(contentParserManager());

        RequestOrchestrator first = builder.build();
        RequestOrchestrator second = builder.build();

        assertNotNull(first);
        assertNotNull(second);
        assertNotSame(first, second, "重复 build 产出互不相同的实例");
    }

    @Test
    void actualResponseWritesOriginExposeAndVaryOnly() {
        RequestOrchestrator orchestrator = orchestratorWith(HttpCorsConfig.builder().build());
        ByteResponseMessage response = newResponse();

        orchestrator.handleCorsHeaders(requestWithOrigin("https://a.com"), response);

        assertEquals("https://a.com", response.headers().get("Access-Control-Allow-Origin"), "通配配置回声实际来源");
        assertEquals("Content-Disposition", response.headers().get("Access-Control-Expose-Headers"));
        assertFalse(response.headers().contains("Access-Control-Allow-Methods"), "非预检不写允许方法");
        assertFalse(response.headers().contains("Access-Control-Allow-Headers"), "非预检不写允许请求头");
        assertFalse(response.headers().contains("Access-Control-Max-Age"), "非预检不写预检缓存时长");
        assertFalse(response.headers().contains("Access-Control-Allow-Credentials"), "默认不允许携带凭证");
        assertTrue(response.headers().values("Vary").contains("Origin"), "回声实际来源必须声明 Vary: Origin");
    }

    @Test
    void absentOrEmptyOriginWritesNoCorsHeaders() {
        RequestOrchestrator orchestrator = orchestratorWith(HttpCorsConfig.builder().build());

        ByteResponseMessage absent = newResponse();
        orchestrator.handleCorsHeaders(requestWithOrigin(null), absent);
        assertFalse(absent.headers().contains("Access-Control-Allow-Origin"), "无 Origin 头不是跨域请求，不写允许来源");
        assertFalse(absent.headers().contains("Vary"), "非跨域请求不写 Vary");

        ByteResponseMessage empty = newResponse();
        orchestrator.handleCorsHeaders(requestWithOrigin(""), empty);
        assertFalse(empty.headers().contains("Access-Control-Allow-Origin"), "空 Origin 头同样不写允许来源");
        assertFalse(empty.headers().contains("Vary"), "空 Origin 头不写 Vary");
    }

    @Test
    void exactOriginWhitelistAcceptsAndRejects() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .build();
        RequestOrchestrator orchestrator = orchestratorWith(config);

        ByteResponseMessage allowed = newResponse();
        orchestrator.handleCorsHeaders(requestWithOrigin("https://a.com"), allowed);
        assertEquals("https://a.com", allowed.headers().get("Access-Control-Allow-Origin"), "白名单内来源回声放行");
        assertTrue(allowed.headers().values("Vary").contains("Origin"));

        ByteResponseMessage rejected = newResponse();
        orchestrator.handleCorsHeaders(requestWithOrigin("https://evil.com"), rejected);
        assertNull(rejected.headers().get("Access-Control-Allow-Origin"), "白名单外来源不写放行头");
        assertFalse(rejected.headers().contains("Vary"), "白名单外来源不写 Vary");
        assertFalse(rejected.headers().contains("Access-Control-Max-Age"), "白名单外来源任何 CORS 头都不写");
    }

    @Test
    void credentialsCombinationBranches() {
        ByteResponseMessage echoed = newResponse();
        orchestratorWith(HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .allowCredentials(true)
                .build())
                .handleCorsHeaders(requestWithOrigin("https://a.com"), echoed);
        assertEquals("true", echoed.headers().get("Access-Control-Allow-Credentials"));
        assertEquals("https://a.com", echoed.headers().get("Access-Control-Allow-Origin"), "凭证模式下回声精确来源");
        assertEquals("Content-Disposition", echoed.headers().get("Access-Control-Expose-Headers"));
        assertTrue(echoed.headers().values("Vary").contains("Origin"));

        // 凭证开启且来源为字面星号：CORS 标准禁止组合，整体跳过不写任何头
        ByteResponseMessage star = newResponse();
        orchestratorWith(HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .allowCredentials(true)
                .build())
                .handleCorsHeaders(requestWithOrigin("*"), star);
        assertFalse(star.headers().contains("Access-Control-Allow-Credentials"), "凭证与字面星号组合整体跳过");
        assertNull(star.headers().get("Access-Control-Allow-Origin"));
        assertFalse(star.headers().contains("Vary"));

        ByteResponseMessage denied = newResponse();
        orchestratorWith(HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .allowCredentials(true)
                .build())
                .handleCorsHeaders(requestWithOrigin("https://evil.com"), denied);
        assertFalse(denied.headers().contains("Access-Control-Allow-Credentials"), "来源未过放行门不写凭证头");
        assertNull(denied.headers().get("Access-Control-Allow-Origin"), "来源未过放行门不写放行头");
        assertFalse(denied.headers().contains("Vary"));
    }

    @Test
    void preflightWithWildcardListsEchoesRequestValues() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of("*"))
                .allowedHeaders(List.of("*"))
                .maxAge(600)
                .build();
        ByteResponseMessage response = newResponse();

        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "PATCH", "Authorization, X-Token"), response);

        assertEquals("https://a.com", response.headers().get("Access-Control-Allow-Origin"));
        assertEquals("PATCH", response.headers().get("Access-Control-Allow-Methods"), "通配方法回显预检请求的方法");
        assertEquals("Authorization,X-Token", response.headers().get("Access-Control-Allow-Headers"),
                "通配请求头回显预检请求的头列表并归一空白");
        assertEquals("600", response.headers().get("Access-Control-Max-Age"), "maxAge 数值转串");
        assertFalse(response.headers().contains("Access-Control-Expose-Headers"), "预检不写可暴露响应头");
        List<String> vary = response.headers().values("Vary");
        assertTrue(vary.contains("Origin"));
        assertTrue(vary.contains("Access-Control-Request-Method"));
        assertTrue(vary.contains("Access-Control-Request-Headers"));
    }

    @Test
    void preflightWithExplicitListsWritesConfiguredValues() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of("GET", "PUT"))
                .allowedHeaders(List.of("X-Token", "Content-Type"))
                .maxAge(600)
                .build();
        ByteResponseMessage response = newResponse();

        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "GET", "X-Token"), response);

        assertEquals("GET,PUT", response.headers().get("Access-Control-Allow-Methods"), "显式方法列表逗号 join");
        assertEquals("X-Token,Content-Type", response.headers().get("Access-Control-Allow-Headers"),
                "显式请求头列表逗号 join");
        assertEquals("600", response.headers().get("Access-Control-Max-Age"));
    }

    @Test
    void preflightWithCredentialsEchoesAuthorization() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .allowedMethods(List.of("*"))
                .allowedHeaders(List.of("*"))
                .allowCredentials(true)
                .build();
        ByteResponseMessage response = newResponse();

        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "GET", "authorization"), response);

        assertEquals("true", response.headers().get("Access-Control-Allow-Credentials"));
        assertEquals("authorization", response.headers().get("Access-Control-Allow-Headers"),
                "凭证模式下 Authorization 必须显式出现在允许列表");
    }

    @Test
    void preflightEchoFiltersInvalidTokensAndWildcard() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of("*"))
                .allowedHeaders(List.of("*"))
                .build();

        ByteResponseMessage filtered = newResponse();
        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "GE T", "X-A, *, Bad Header, X-A"), filtered);
        assertFalse(filtered.headers().contains("Access-Control-Allow-Methods"), "非法方法不回显");
        assertEquals("X-A", filtered.headers().get("Access-Control-Allow-Headers"),
                "非法 token 与字面星号被丢弃，重复项去重");
        assertEquals("3600", filtered.headers().get("Access-Control-Max-Age"), "预检缓存时长照常写出");

        ByteResponseMessage star = newResponse();
        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "*", "*"), star);
        assertFalse(star.headers().contains("Access-Control-Allow-Methods"), "字面星号方法不回显");
        assertFalse(star.headers().contains("Access-Control-Allow-Headers"), "字面星号请求头不回显");
    }

    @Test
    void preflightWithoutRequestedHeadersOmitsAllowHeaders() {
        ByteResponseMessage response = newResponse();

        orchestratorWith(HttpCorsConfig.builder().build()).handleCorsHeaders(
                preflightRequest("https://a.com", "GET", null), response);

        assertEquals("GET,POST,PUT,DELETE", response.headers().get("Access-Control-Allow-Methods"),
                "默认方法为显式列表");
        assertFalse(response.headers().contains("Access-Control-Allow-Headers"),
                "预检未请求自定义头时不写允许请求头");
    }

    @Test
    void nonPreflightRequestWithRequestHeadersTreatedAsActualResponse() {
        FullHttpRequest request = requestWithOrigin("https://a.com");
        request.headers().set("Access-Control-Request-Method", "GET");
        request.headers().set("Access-Control-Request-Headers", "X-Token");
        ByteResponseMessage response = newResponse();

        orchestratorWith(HttpCorsConfig.builder().build()).handleCorsHeaders(request, response);

        assertEquals("Content-Disposition", response.headers().get("Access-Control-Expose-Headers"));
        assertFalse(response.headers().contains("Access-Control-Allow-Methods"), "非 OPTIONS 不按预检处理");
        assertFalse(response.headers().contains("Access-Control-Allow-Headers"));
        assertFalse(response.headers().contains("Access-Control-Max-Age"));
    }

    @Test
    void emptyExplicitListsOmitCorrespondingHeaders() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of())
                .allowedHeaders(List.of())
                .exposedHeaders(List.of())
                .build();

        ByteResponseMessage preflight = newResponse();
        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "GET", "X-Token"), preflight);
        assertFalse(preflight.headers().contains("Access-Control-Allow-Methods"), "空方法列表不写该头");
        assertFalse(preflight.headers().contains("Access-Control-Allow-Headers"), "空请求头列表不写该头");
        assertEquals("3600", preflight.headers().get("Access-Control-Max-Age"));

        ByteResponseMessage actual = newResponse();
        orchestratorWith(config).handleCorsHeaders(requestWithOrigin("https://a.com"), actual);
        assertFalse(actual.headers().contains("Access-Control-Expose-Headers"), "空暴露头列表不写该头");
    }

    @Test
    void wildcardExposeHeadersWrittenWhenCredentialsOff() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .exposedHeaders(List.of("*"))
                .build();
        ByteResponseMessage response = newResponse();

        orchestratorWith(config).handleCorsHeaders(requestWithOrigin("https://a.com"), response);

        assertEquals("*", response.headers().get("Access-Control-Expose-Headers"),
                "未开启凭证时暴露头通配合法");
    }

    @Test
    void zeroMaxAgeWrittenOnPreflight() {
        HttpCorsConfig config = HttpCorsConfig.builder().maxAge(0).build();
        ByteResponseMessage response = newResponse();

        orchestratorWith(config).handleCorsHeaders(
                preflightRequest("https://a.com", "GET", null), response);

        assertEquals("0", response.headers().get("Access-Control-Max-Age"), "0 秒合法，表示不缓存");
    }

    @Test
    void wildcardOriginValueEchoedWhenCredentialsOff() {
        ByteResponseMessage response = newResponse();

        orchestratorWith(HttpCorsConfig.builder().build())
                .handleCorsHeaders(requestWithOrigin("*"), response);

        assertEquals("*", response.headers().get("Access-Control-Allow-Origin"),
                "未开启凭证时字面星号来源按普通来源回声");
        assertEquals("Content-Disposition", response.headers().get("Access-Control-Expose-Headers"));
        assertFalse(response.headers().contains("Access-Control-Allow-Credentials"));
    }

    @Test
    void nullArgumentsRejectedAtFlowEntry() {
        RequestOrchestrator orchestrator = orchestratorWith(HttpCorsConfig.builder().build());
        EmbeddedChannel channel = new EmbeddedChannel();
        SequencedHttpConnection session = new SequencedHttpConnection(channel, 1);

        NullPointerException e1 = assertThrows(NullPointerException.class, () -> orchestrator.orchestrate(null, session));
        assertEquals("request must not be null", e1.getMessage());
        FullHttpRequest submissionRequest = requestWith(HttpMethod.GET, null);
        NullPointerException e2 = assertThrows(NullPointerException.class, () -> orchestrator.orchestrate(submissionRequest, null));
        assertEquals("connect session must not be null", e2.getMessage());
        assertEquals(1, submissionRequest.refCnt(), "会话缺失时只归还编排器自持的引用，调用方引用不受影响");
        submissionRequest.release();

        assertNull(channel.readOutbound(), "入口判空拒收不产生任何出站");
        drainOutbound(channel);
    }

    @Test
    void chainResultWrittenWithCorsAndCallerReferenceKept() {
        FixedResultMiddleware chain = new FixedResultMiddleware("hello");
        RequestOrchestrator orchestrator = flowOrchestrator(chain, new ExceptionHandlerManager(Set.of()));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, "https://a.com");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertTrue(chain.invoked().get(), "普通请求进入中间件链");
        HttpResponse head = readHead(channel);
        assertEquals(HttpResponseStatus.OK, head.getStatus());
        assertEquals("text/html;charset=UTF-8", head.headers().get("Content-Type"), "链结果经转化链按字符串产出响应");
        assertEquals("hello", new String(readBody(channel), StandardCharsets.UTF_8), "正文为链返回的字符串");
        assertEquals("https://a.com", head.headers().get("Access-Control-Allow-Origin"), "正常响应写出 CORS 头");
        assertEquals(1, request.refCnt(), "写出后编排器归还自持引用，调用方引用仍在");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void corsAssemblyFailureDegradesWithoutBlockingWrite() {
        WritingProbeHandler handler = new WritingProbeHandler();
        CorsFailureMessage message = new CorsFailureMessage();
        RequestOrchestrator orchestrator = RequestOrchestrator.builder()
                .middleware(new FixedResultMiddleware(message))
                .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of(handler)))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())
                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(contentParserManager())
                .build();
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, "https://a.com");

        assertDoesNotThrow(() -> orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1)),
                "CORS 头装配失败不得逃出编排流程");

        assertTrue(handler.wasWritten(), "CORS 装配失败只降级，写出流程照常进入写出处理器");
        assertNull(message.headers().get("Access-Control-Allow-Origin"),
                "CORS 装配失败的响应按无 CORS 头降级写出");
        assertEquals(1, request.refCnt(), "CORS 降级不改变请求引用归还时机");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void defaultCharsetFlowsToResponseEncoding() {
        java.nio.charset.Charset gbk = java.nio.charset.Charset.forName("GBK");
        FixedResultMiddleware chain = new FixedResultMiddleware("你好");
        RequestOrchestrator orchestrator = RequestOrchestrator.builder()
                .middleware(chain)
                .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("t")))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())                .defaultCharset(gbk)
                .contentParserManager(new HttpContentParserManager(gbk, List.of()))
                .build();
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        HttpResponse head = readHead(channel);
        assertEquals("text/html;charset=GBK", head.headers().get("Content-Type"),
                "装配期缺省字符集贯通转化链决定响应编码");
        assertEquals("你好", new String(readBody(channel), gbk), "正文与声明同源编码");
        assertEquals(1, request.refCnt(), "写出后编排器归还自持引用，调用方引用仍在");
        request.release();
        drainOutbound(channel);
    }

    /** 按指定链头与会话管理器实例装配九组件齐备的编排器（默认通配 cors、非受限虚拟线程资源）。 */
    private static RequestOrchestrator orchestratorWithChainAndManager(Middleware chain, SessionManager manager) {
        return RequestOrchestrator.builder()
                .middleware(chain)
                .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("test-token-flow")))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> manager)                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(contentParserManager())
                .build();
    }

    @Test
    void safeScopeWrapsChainExecutionAndExitsAfter() {
        List<String> events = new ArrayList<>();
        RequestOrchestrator orchestrator = orchestratorWithChainAndManager(
                new EventRecordingMiddleware(events), new ScopeRecordingSessionManager(events));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertEquals(List.of("enter", "chain", "exit"), events,
                "编排器把链执行整体放入会话管理器的安全作用域，链结果产出后作用域退出");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void safeScopeExitsWhenChainThrows() {
        List<String> events = new ArrayList<>();
        ThrowingMiddleware chain = new ThrowingMiddleware(new IllegalStateException("boom"));
        RequestOrchestrator orchestrator = orchestratorWithChainAndManager(
                chain, new ScopeRecordingSessionManager(events));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertEquals(List.of("enter", "exit"), events,
                "链抛出异常时作用域同样先退出再进入异常处理路径，兜底页不泄漏读锁");
        assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, readHead(channel).getStatus());
        request.release();
        drainOutbound(channel);
    }

    @Test
    void optionsPreflightDoesNotEnterSafeScope() {
        List<String> events = new ArrayList<>();
        FixedResultMiddleware chain = new FixedResultMiddleware("must-not-be-written");
        RequestOrchestrator orchestrator = orchestratorWithChainAndManager(
                chain, new ScopeRecordingSessionManager(events));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.OPTIONS, "https://a.com");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertTrue(events.isEmpty(), "OPTIONS 预检不进 startMiddleware，不进入安全作用域");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void optionsPreflightAnswersEmptyOkWithoutEnteringChain() {
        FixedResultMiddleware chain = new FixedResultMiddleware("must-not-be-written");
        RequestOrchestrator orchestrator = flowOrchestrator(chain, new ExceptionHandlerManager(Set.of()));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = preflightRequest("https://a.com", "GET", "X-Token");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertFalse(chain.invoked().get(), "OPTIONS 预检不进中间件链");
        HttpResponse head = readHead(channel);
        assertEquals(HttpResponseStatus.OK, head.getStatus(), "预检直接回 200");
        assertEquals("0", head.headers().get("Content-Length"), "预检空正文");
        assertEquals("https://a.com", head.headers().get("Access-Control-Allow-Origin"), "预检写出 CORS 头");
        assertEquals("GET,POST,PUT,DELETE", head.headers().get("Access-Control-Allow-Methods"));
        assertEquals("3600", head.headers().get("Access-Control-Max-Age"));
        assertArrayEquals(new byte[0], readBody(channel), "预检空正文");
        assertEquals(1, request.refCnt(), "预检路径同样只归还编排器自持的引用");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void unregisteredThrowableFallsToServerErrorPageStillWithCors() {
        ThrowingMiddleware chain = new ThrowingMiddleware(new IllegalStateException("boom"));
        RequestOrchestrator orchestrator = flowOrchestrator(chain, new ExceptionHandlerManager(Set.of()));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, "https://a.com");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        HttpResponse head = readHead(channel);
        assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, head.getStatus(), "无注册处理器的异常落 500 兜底");
        String body = new String(readBody(channel), StandardCharsets.UTF_8);
        assertTrue(body.contains("500 Internal Server Error"), "兜底页为 500 错误页");
        assertTrue(body.contains("java.lang.IllegalStateException"), "页面携带异常类型");
        assertEquals("https://a.com", head.headers().get("Access-Control-Allow-Origin"), "异常响应同样写出 CORS 头");
        assertEquals(1, request.refCnt(), "异常路径同样只归还编排器自持的引用");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void routerNotMatchThrowableFallsToNotFoundPage() {
        ThrowingMiddleware chain = new ThrowingMiddleware(
                new RouteHandlerException("router not found: GET /missing", ErrorCode.RouterNotMatch));
        RequestOrchestrator orchestrator = flowOrchestrator(chain, new ExceptionHandlerManager(Set.of()));
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertEquals(HttpResponseStatus.NOT_FOUND, readHead(channel).getStatus(), "路由未匹配异常落 404 页");
        String body = new String(readBody(channel), StandardCharsets.UTF_8);
        assertTrue(body.contains("404 Not Found"), "页面为 404 错误页");
        assertTrue(body.contains("router not found: GET /missing"), "页面携带未匹配消息");
        assertEquals(1, request.refCnt());
        request.release();
        drainOutbound(channel);
    }

    @Test
    void registeredHandlerValueWrittenAsResponse() {
        ThrowingMiddleware chain = new ThrowingMiddleware(new IllegalStateException("boom"));
        ExceptionHandlerManager handlers = new ExceptionHandlerManager(Set.of(new StateFailureHandler()));
        RequestOrchestrator orchestrator = flowOrchestrator(chain, handlers);
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertEquals(HttpResponseStatus.OK, readHead(channel).getStatus(), "处理器返回值经结果转化链正常产出");
        assertEquals("handled:boom", new String(readBody(channel), StandardCharsets.UTF_8), "透传处理器返回值");
        assertEquals(1, request.refCnt());
        request.release();
        drainOutbound(channel);
    }

    @Test
    void rejectedOrchestrationWritesTooManyRequestsAndReleases() throws InterruptedException {
        VirtualThreadMicroTaskExecutor resource = VirtualThreadMicroTaskExecutor.ofLimited(1, 0, 0, "reject-flow", false);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        resource.run(() -> {
            started.countDown();
            try {
                hold.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, signal -> {
            if (signal.finallyType() == FinallyType.NOT_ACCEPT) {
                fail("占额任务不应未受理");
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS), "占额任务已启动并持有唯一资源");
        try {
            FixedResultMiddleware chain = new FixedResultMiddleware("not-used");
            RequestOrchestrator orchestrator = flowOrchestrator(chain, new ExceptionHandlerManager(Set.of()), resource);
            EmbeddedChannel channel = new EmbeddedChannel();
            FullHttpRequest request = requestWith(HttpMethod.GET, "https://a.com");

            orchestrator.orchestrate(request, new SequencedHttpConnection(channel, 1));

            assertFalse(chain.invoked().get(), "拒绝分支不进中间件链");
            HttpResponse head = readHead(channel);
            assertEquals(HttpResponseStatus.TOO_MANY_REQUESTS, head.getStatus(), "拒绝分支写出 429");
            assertEquals("too many request", new String(readBody(channel), StandardCharsets.UTF_8), "429 正文与旧线一致");
            assertFalse(head.headers().contains("Access-Control-Allow-Origin"), "拒绝分支不经 CORS 处理");
            assertEquals(1, request.refCnt(), "拒绝分支只归还编排器自持的引用，调用方引用仍在");
            request.release();
            drainOutbound(channel);
        } finally {
            hold.countDown();
        }
    }

    // 第十三批锚：请求日志文案格式化——阈值 1000000 纳秒以上按毫秒计、以下（含恰好 1 毫秒）按微秒计，
    // 状态措辞 success/fail，与旧线调度器输出逐字一致。
    @Test
    void requestLogMessageUsesMillisAboveOneMillisecond() {
        assertEquals("GET /api/item cost:2ms state:success",
                RequestOrchestrator.buildRequestLogMessage("GET", "/api/item", 2_500_000L, true));
        assertEquals("GET /api/item cost:1ms state:success",
                RequestOrchestrator.buildRequestLogMessage("GET", "/api/item", 1_000_001L, true),
                "恰超阈值按毫秒计（整除取商）");
    }

    @Test
    void requestLogMessageUsesMicrosecondsUpToOneMillisecond() {
        assertEquals("GET /api/item cost:1000us state:success",
                RequestOrchestrator.buildRequestLogMessage("GET", "/api/item", 1_000_000L, true),
                "恰好 1 毫秒走微秒档（旧线阈值为严格大于）");
        assertEquals("GET /api/item cost:500us state:success",
                RequestOrchestrator.buildRequestLogMessage("GET", "/api/item", 500_000L, true));
    }

    @Test
    void requestLogMessageMarksFailStateOnUnsuccessfulWrite() {
        assertEquals("POST /submit cost:12us state:fail",
                RequestOrchestrator.buildRequestLogMessage("POST", "/submit", 12_345L, false),
                "微秒整除取商、失败措辞 fail");
    }

    // ---------- 上下文装配：请求转化为消息与请求体内容 ----------

    /** 九组件齐备的建造者（默认通配 cors、空异常处理器表），链头由调用方给定，内容解析器管理器取内置。 */
    private static RequestOrchestrator.Builder builderWith(Middleware chain) {
        return builderWith(chain, contentParserManager());
    }

    /** 九组件齐备的建造者，链头与内容解析器管理器由调用方给定。 */
    private static RequestOrchestrator.Builder builderWith(Middleware chain, HttpContentParserManager parserManager) {
        return RequestOrchestrator.builder()
                .middleware(chain)
                .resourceManager(testResourceManager(VirtualThreadMicroTaskExecutor.ofUnlimited("test-orchestrator")))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(parserManager);
    }

    @Test
    void contextAssembledWithMessageAndParsedContent() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ContextCapturingMiddleware chain = new ContextCapturingMiddleware();
        RequestOrchestrator orchestrator = builderWith(chain).build();
        FullHttpRequest request = Requests.postJson("/submit", "{\"name\":\"alice\"}");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        HttpContext context = chain.captured();
        assertNotNull(context, "链进入时上下文已装配");
        assertEquals(HttpRequestMethod.POST, context.message().method(), "请求方式来自请求行");
        assertEquals("/submit", context.message().requestLine().target().path(), "地址由请求转化为消息");
        assertEquals("{\"name\":\"alice\"}", assertInstanceOf(String.class, context.message().content()),
                "JSON 请求体分派给内置 JSON 解析器，装配上下文时已解码为字符串");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void headRequestSkipsBodyParsing() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ContextCapturingMiddleware chain = new ContextCapturingMiddleware();
        RequestOrchestrator orchestrator = builderWith(chain).build();
        FullHttpRequest request = Requests.head("/x");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        HttpRequestMessage<?> message = chain.captured().message();
        assertInstanceOf(VoidRequestMessage.class, message, "HEAD 不进内容解析器，无请求体装配为无体消息");
        assertNull(message.content(), "无体消息不携带内容");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void invalidRequestBodyFailsAtAssemblyBeforeChain() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ContextCapturingMiddleware chain = new ContextCapturingMiddleware();
        RequestOrchestrator orchestrator = builderWith(chain).build();
        FullHttpRequest request = Requests.postJson("/submit", "not a json");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertNull(chain.captured(), "请求体解析失败发生在装配上下文时，链不进入");
        assertEquals(HttpResponseStatus.BAD_REQUEST, readHead(channel).getStatus(),
                "解析异常按客户端输入错误落 400 兜底页");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void customContentParserOfInjectedManagerIsDispatched() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ContextCapturingMiddleware chain = new ContextCapturingMiddleware();
        HttpContentParserManager parserManager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(new MarkedContentParser()));
        RequestOrchestrator orchestrator = builderWith(chain, parserManager).build();
        FullHttpRequest request = Requests.raw(HttpMethod.GET, "/x", "text/csv", "a,b", StandardCharsets.UTF_8);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertSame(MarkedContentParser.MARKER, chain.captured().message().content(),
                "注入的管理器所持有的自定义解析器按类型分派，其产出进上下文");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void requestStaysAliveThroughChainAndSelfReferenceReleasedAfterResponseWrite() {
        // 请求生命周期的钉：链执行期间请求仍有效，表单字段经消息可读；
        // 编排器自持的引用在响应写出后的流程收尾归还，调用方引用不受影响
        EmbeddedChannel channel = new EmbeddedChannel();
        FullHttpRequest request = Requests.postForm("/submit", "name=alice");
        AtomicInteger refCntAtChain = new AtomicInteger(-1);
        AtomicReference<String> nameAtChain = new AtomicReference<>();
        Middleware chain = new Middleware() {
            @Override
            public Object invoke(HttpContext ctx) {
                refCntAtChain.set(request.refCnt());
                nameAtChain.set(ctx.message() instanceof FormRequestMessage form
                        ? form.content().formParams().get("name").getFirst() : null);
                return "hello";
            }
        };
        RequestOrchestrator orchestrator = builderWith(chain).build();

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertEquals(2, refCntAtChain.get(), "链执行期间调用方引用与编排器自持引用均未被归还");
        assertEquals("alice", nameAtChain.get(), "请求体内容经消息可读");
        assertEquals(1, request.refCnt(), "响应写出后编排器归还自持引用，调用方引用仍在");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void httpResponseMessageReturnedByChainIsWrittenAsIs() {
        // 透传的钉：链内直接返回响应消息时不再经结果转化处理器装配，状态行与正文按消息原样写出
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteResponseMessage returned = new ByteResponseMessage(
                StatusLine.CREATED, "raw".getBytes(StandardCharsets.UTF_8));
        returned.headers().set("Content-Type", "text/plain");
        Middleware chain = new Middleware() {
            @Override
            public Object invoke(HttpContext ctx) {
                return returned;
            }
        };
        RequestOrchestrator orchestrator = builderWith(chain).build();
        FullHttpRequest request = requestWith(HttpMethod.GET, "/direct");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        HttpResponse head = readHead(channel);
        assertEquals(HttpResponseStatus.CREATED, head.getStatus(), "消息的状态行原样写出");
        assertEquals("raw", new String(readBody(channel), StandardCharsets.UTF_8), "消息的正文原样写出");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void requestIsAliveUntilResponseWrittenEvenOnChainFailure() {
        // 释放时机的钉：链内异常与兜底页写出期间请求始终有效，CORS 头按来源快照写出，
        // 响应写出后编排器才归还自持引用
        EmbeddedChannel channel = new EmbeddedChannel();
        RequestOrchestrator orchestrator = flowOrchestrator(
                new ThrowingMiddleware(new IllegalStateException("boom")), new ExceptionHandlerManager(Set.of()));
        ReleaseAwareRequest request = new ReleaseAwareRequest(HttpMethod.GET, "/guard", "https://a.com");

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertEquals(1, request.refCnt(), "响应写出后编排器归还自持引用，调用方引用仍在");
        request.release();
        HttpResponse head = readHead(channel);
        assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, head.getStatus(), "链内异常落兜底页");
        assertEquals("https://a.com", head.headers().get("Access-Control-Allow-Origin"),
                "CORS 头按来源快照写出");
        drainOutbound(channel);
    }

    @Test
    void missingConnectSessionReleasesOwnReferenceBeforeThrowing() {
        // 入口校验的钉：会话缺失在提交前拒收，不进入虚拟线程；编排入口先归还自持引用再抛出
        RequestOrchestrator orchestrator = flowOrchestrator(new NoopMiddleware(),
                new ExceptionHandlerManager(Set.of()), new ThrowingVirtualThreadMicroTaskExecutor());
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        NullPointerException failure = assertThrows(NullPointerException.class,
                () -> orchestrator.orchestrate(request, null));

        assertEquals("connect session must not be null", failure.getMessage(), "提交前拒收而非提交失败");
        assertEquals(1, request.refCnt(), "会话缺失时只归还编排器自持的引用，调用方引用不受影响");
        request.release();
    }

    @Test
    void submissionFailureReleasesOwnReferenceBeforeThrowing() {
        // 提交失败的钉：线程创建失败时任务不执行，未受理收尾先于异常抛出统一回写 429，并归还编排入口自持的引用
        EmbeddedChannel channel = new EmbeddedChannel();
        RequestOrchestrator orchestrator = flowOrchestrator(new NoopMiddleware(),
                new ExceptionHandlerManager(Set.of()), new ThrowingVirtualThreadMicroTaskExecutor());
        FullHttpRequest request = requestWith(HttpMethod.GET, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> orchestrator.orchestrate(request, new SequencedHttpConnection(channel, 1)));

        assertEquals("thread start failed", failure.getMessage(), "提交失败原样抛出");
        assertEquals(HttpResponseStatus.TOO_MANY_REQUESTS, readHead(channel).getStatus(),
                "未受理统一按拒绝处理，先于异常抛出回写 429");
        assertEquals(1, request.refCnt(), "提交失败时只归还编排器自持的引用，调用方引用仍在");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void closeableContentIsClosedByOrchestratorAtFinish() {
        // 释放收口归属的钉：持有资源的内容（实现 AutoCloseable）由编排器在请求收尾统一关闭，上下文不承载释放入口
        EmbeddedChannel channel = new EmbeddedChannel();
        ContextCapturingMiddleware chain = new ContextCapturingMiddleware();
        ClosableProbeContent probe = new ClosableProbeContent();
        HttpContentParserManager parserManager = new HttpContentParserManager(StandardCharsets.UTF_8,
                List.of(new FixedContentParser(probe)));
        RequestOrchestrator orchestrator = builderWith(chain, parserManager).build();
        FullHttpRequest request = Requests.raw(HttpMethod.GET, "/x", "x-test/probe", "body", StandardCharsets.UTF_8);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertTrue(probe.closed, "持有资源的内容由编排器在请求收尾关闭");
        request.release();
        drainOutbound(channel);
    }

    @Test
    void closeableContentClosedWhenChainThrows() {
        // 异常边界的钉：内容产出后链内抛出，内容仍由编排器在同一异常边界内关闭，不随异常逃逸
        EmbeddedChannel channel = new EmbeddedChannel();
        ClosableProbeContent probe = new ClosableProbeContent();
        HttpContentParserManager parserManager = new HttpContentParserManager(StandardCharsets.UTF_8,
                List.of(new FixedContentParser(probe)));
        RequestOrchestrator orchestrator = builderWith(
                new ThrowingMiddleware(new IllegalStateException("boom")), parserManager).build();
        FullHttpRequest request = Requests.raw(HttpMethod.GET, "/x", "x-test/probe", "body", StandardCharsets.UTF_8);

        orchestrator.doOrchestrate(request, new SequencedHttpConnection(channel, 1));

        assertTrue(probe.closed, "链内异常时内容仍在编排器异常边界内关闭");
        assertEquals(1, request.refCnt(), "请求的调用方引用仍在");
        request.release();
        assertEquals(HttpResponseStatus.INTERNAL_SERVER_ERROR, readHead(channel).getStatus(), "链内异常落兜底页");
        drainOutbound(channel);
    }

    /** 链成员：捕获进入的上下文并返回固定字符串。 */
    private static class ContextCapturingMiddleware extends Middleware {
        private final AtomicReference<HttpContext> captured = new AtomicReference<>();

        @Override
        public Object invoke(HttpContext ctx) {
            captured.set(ctx);
            return "hello";
        }

        HttpContext captured() {
            return captured.get();
        }
    }

    /** 释放感知请求：引用计数归零后再读取请求行或请求头即抛错，用于钉住释放发生在全部请求读取之后。 */
    private static final class ReleaseAwareRequest extends DefaultFullHttpRequest {
        ReleaseAwareRequest(HttpMethod method, String uri, String origin) {
            super(HttpVersion.HTTP_1_1, method, uri);
            if (origin != null) {
                super.headers().set("Origin", origin);
            }
        }

        private void requireAlive(String accessor) {
            if (refCnt() == 0) {
                throw new IllegalStateException("request released, but " + accessor + " was called");
            }
        }

        @Override
        public HttpMethod method() {
            requireAlive("method");
            return super.method();
        }

        @Override
        public String uri() {
            requireAlive("uri");
            return super.uri();
        }

        @Override
        public HttpHeaders headers() {
            requireAlive("headers");
            return super.headers();
        }
    }

    /** 提交即失败的虚拟线程资源：模拟线程创建失败，任务不执行，收尾以未受理情形触发后抛出。 */
    private static final class ThrowingVirtualThreadMicroTaskExecutor extends VirtualThreadMicroTaskExecutor {
        ThrowingVirtualThreadMicroTaskExecutor() {
            super("throwing-resource");
        }

        @Override
        public Thread run(Runnable task, FinallyHandler finallyHandler) {
            finallyHandler.onFinally(new FinallySignal(FinallySignal.CallbackThread.SUBMITTER, FinallyType.NOT_ACCEPT));
            throw new IllegalStateException("thread start failed");
        }
    }

    /** 自定义解析器：承接 text/csv 并返回标记内容对象，用于证明注册后的分派。 */
    private static class MarkedContentParser implements HttpContentParser {

        static final Object MARKER = new Object();

        @Override
        public Set<ContentType> contentTypes() {
            return Set.of(ContentType.create("text/csv"));
        }

        @Override
        public Object parse(FullHttpRequest request, Charset defaultCharset) {
            return MARKER;
        }
    }

    /** 关闭通道探针内容：实现 AutoCloseable，记录 close 是否被触发。 */
    private static final class ClosableProbeContent implements AutoCloseable {
        private boolean closed;

        @Override
        public void close() {
            closed = true;
        }
    }

    /** 自定义解析器：恒产出给定内容对象，供关闭时机钉用例投喂持有资源的内容。 */
    private record FixedContentParser(Object produced) implements HttpContentParser {

        @Override
        public Set<ContentType> contentTypes() {
            return Set.of(ContentType.create("x-test/probe"));
        }

        @Override
        public Object parse(FullHttpRequest request, Charset defaultCharset) {
            return produced;
        }
    }

    /** 链成员：进链时记录 chain 事件并返回固定字符串。 */
    private static class EventRecordingMiddleware extends Middleware {
        private final List<String> events;

        EventRecordingMiddleware(List<String> events) {
            this.events = events;
        }

        @Override
        public Object invoke(HttpContext ctx) {
            events.add("chain");
            return "hello";
        }
    }

    /** 记录安全作用域进出次序的会话管理器桩；其余方法不被编排流程触发，留空实现。 */
    private static class ScopeRecordingSessionManager implements SessionManager {
        private final List<String> events;

        ScopeRecordingSessionManager(List<String> events) {
            this.events = events;
        }

        @Override
        public <T> T sessionSafeScope(Function<SessionManager, T> action) {
            events.add("enter");
            try {
                return action.apply(this);
            } finally {
                events.add("exit");
            }
        }

        @Override
        public void setAttr(String sessionId, String key, Object value) {
        }

        @Override
        public void setAttr(String sessionId, String key, Object value, long timeout) {
        }

        @Override
        public Object getAttr(String sessionId, String key) {
            return null;
        }

        @Override
        public <T> T getAttr(String sessionId, String key, Class<T> clazz) {
            return null;
        }

        @Override
        public void remAttr(String sessionId, String key) {
        }

        @Override
        public boolean exist(String sessionId) {
            return false;
        }

        @Override
        public boolean createSessionMap(String sessionId) {
            return false;
        }

        @Override
        public void sessionGC(long checkTime, long maxNotUseTime, long sessionNumThreshold) {
        }

        @Override
        public String sessionManagerName() {
            return "token recording session manager";
        }

        @Override
        public void expireAt(String sessionId) {
        }
    }

    /** 返回固定结果并记录是否被进入的链成员。 */
    private static class FixedResultMiddleware extends Middleware {
        private final Object result;
        private final AtomicBoolean invoked = new AtomicBoolean();

        FixedResultMiddleware(Object result) {
            this.result = result;
        }

        @Override
        public Object invoke(HttpContext ctx) {
            invoked.set(true);
            return result;
        }

        AtomicBoolean invoked() {
            return invoked;
        }
    }

    /**
     * 首次读头即抛错、其后恢复正常的响应消息：用于钉住 CORS 头装配失败只降级不阻断。
     * 请求不带 Cookie 与会话，CORS 装配是流程中对消息头的首次读取，异常落在此处。
     */
    private static final class CorsFailureMessage extends HttpResponseMessage<String> implements WriteHandlerSubscribe {

        private final AtomicInteger headerCalls = new AtomicInteger();

        CorsFailureMessage() {
            super(StatusLine.OK, "body");
            super.headers().set("Content-Type", "text/plain");
        }

        @Override
        public Headers headers() {
            if (headerCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("cors assembly failure");
            }
            return super.headers();
        }

        @Override
        public Class<? extends MessageWriteHandler> subscriber() {
            return WritingProbeHandler.class;
        }
    }

    /** 写出处理器：只记录被写出并上报成功，供钉住写出流程是否被 CORS 装配失败阻断。 */
    private static final class WritingProbeHandler implements MessageWriteHandler {

        private final AtomicBoolean written = new AtomicBoolean(false);

        @Override
        public void write(HttpConnection connection, HttpResponseMessage<?> message, Callback callback) {
            written.set(true);
            callback.onFinally(null, CallbackType.FINISHED);
        }

        boolean wasWritten() {
            return written.get();
        }
    }

    /** 抛出固定异常的链成员。 */
    private static class ThrowingMiddleware extends Middleware {
        private final RuntimeException failure;

        ThrowingMiddleware(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public Object invoke(HttpContext ctx) {
            throw failure;
        }
    }

    /** 异常处理器：认领 IllegalStateException 并返回固定字符串。 */
    public static class StateFailureHandler {
        public String handleStateFailure(IllegalStateException failure) {
            return "handled:" + failure.getMessage();
        }
    }
}
