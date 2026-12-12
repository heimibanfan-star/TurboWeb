package top.turboweb.http.orchestrator;

import io.netty.handler.codec.http.*;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.context.*;
import top.turboweb.http.connection.HttpConnection;
import top.turboweb.http.cookie.DefaultHttpCookies;
import top.turboweb.http.cookie.HttpCookies;
import top.turboweb.http.session.DefaultHttpSession;
import top.turboweb.http.session.HttpSession;
import top.turboweb.http.session.SessionManager;
import top.turboweb.http.session.SessionCookieNames;
import top.turboweb.http.session.SessionManagerHolder;
import top.turboweb.http.middleware.Middleware;
import top.turboweb.http.orchestrator.parser.HttpContentParserManager;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.message.HeaderNames;
import top.turboweb.http.core.message.HttpResponseMessage;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.orchestrator.writer.MessageWriteHandler;
import top.turboweb.http.orchestrator.writer.ResponseMessageWriter;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.server.inbound.StreamInBoundHttpData;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.RequestLine;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.http.core.message.VoidRequestMessage;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.request.JsonRequestMessage;
import top.turboweb.http.response.HttpResult;
import top.turboweb.server.application.ResourceManager;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * 请求编排器：以建造者装配九个协作组件——中间件链、微任务执行器、
 * 响应消息写出器、结果转化处理器管理器、cors 配置、异常处理器管理器、
 * 会话管理器持有者、缺省字符集与请求体内容解析器管理器
 * （{@link HttpContentParserManager}，由装配方按缺省字符集与自定义解析器建立后传入）。
 * <p>
 * 组件全部 final、构造后不可变更；非空契约两级拒收：
 * 建造者配置方法对 null 入参即时拒绝，{@link Builder#build()} 对缺配组件拒绝并指名。
 * 写出侧资源由响应消息写出器的写出处理器经装配期注入的资源提供者自取，本类不承载其生命周期；
 * 微任务执行器、中间件链与会话管理器持有者仅持有、不负责其生命周期。
 * </p>
 * <p>
 * 已实现的流程：{@link #orchestrate} 把请求任务提交到微任务执行器，
 * 任务未受理（资源耗尽、排队放弃或线程未能启动）时直接写出 HTTP 429 响应；
 * {@link #doOrchestrate} 在任务线程内执行完整编排——OPTIONS 预检（携带
 * Access-Control-Request-Method）不进中间件链、直接以空正文 200 携带 CORS 响应头应答；
 * 其余请求（含非预检 OPTIONS）先转化为上下文的消息、
 * 按内容类型把请求体分块流交给解析器产出内容对象，随后执行中间件链并经结果转化链产出响应消息，
 * 过程中抛出的异常交由异常处理器管理器产出处理结果后转化，响应消息统一经
 * {@link HttpCorsHandler} 写入 CORS 头后写出。
 * 请求以流式载体传入：请求头随载体给出，请求体以分块热流交付，解析在任务线程内阻塞消费。
 * 两个入口都在使用前自行持有请求头引用、用完归还自己持有的那一份，
 * 不触碰调用方的引用：经 {@link #orchestrate} 提交时先 retain 自持，再由微任务执行器的
 * 收尾回调在每次提交的收尾处统一归还——任务执行完毕与任务未受理两种收尾
 * 必然触发且仅触发一次，未受理路径在回调内先写出 429 再归还；直接调用
 * {@link #doOrchestrate} 时同理，在响应写出后的收尾处归还自持引用。
 * 两路收尾同时无条件终止载体的请求体流：预检、HEAD、类型未命中、解析或装配中途失败
 * 都可能留下未被消费的分块，终止使其就地释放并让入站门恢复读控，已收齐的流终止为空操作。
 * 请求方法、URI 与来源头在流程入口快照，链执行后写 CORS 头与请求日志只读快照。
 * 写出回调在写出正常结束时以 DEBUG 级打印请求日志（方法、URI、耗时、写出成败），
 * 展示与否由日志级别控制，响应被忽略的长生命周期写出不记录。
 * </p>
 * <p><b>线程安全性：</b>实例设计为单例共享，可在任意线程调用。</p>
 */
public class RequestOrchestrator {

    /** 请求日志记录器，走 netty 标准日志通道，DEBUG 级输出。 */
    private static final InternalLogger log = InternalLoggerFactory.getInstance(RequestOrchestrator.class);
    /**
     * 请求体兜底终止原因：收尾无条件终止载体时传入，未被消费的分块以此原因丢弃。
     * 共享哨兵实例，只作原因标识用，不承载堆栈与附加信息，任何路径都不改写它。
     */
    private static final Throwable BODY_DISCARDED = new IllegalStateException("request body is discarded");
    /** 中间件链链头，请求处理流程的入口组件。 */
    private final Middleware middleware;
    /** 微任务执行器，承载请求任务的调度与限流。 */
    private final MicroTaskExecutor microTaskExecutor;
    /** 响应消息写出器，按消息类型与消息声明的写出处理器路由写出。 */
    private final ResponseMessageWriter responseMessageWriter;
    /** 结果转化处理器，把业务返回值装配为响应消息。 */
    private final ResultToMessageHandler resultToMessageHandler;
    /** CORS 响应头处理器，按配置的判定规则为响应消息写入 CORS 头。 */
    private final HttpCorsHandler corsHandler;
    /** 异常处理器管理器，按异常类型匹配处理器产出处理结果。 */
    private final ExceptionHandlerManager exceptionHandlerManager;
    /** 会话管理器持有者，构建请求上下文时提供会话存储。 */
    private final SessionManagerHolder sessionManagerHolder;
    /** 缺省字符集（装配期由 HttpConfig 判定），随请求传入上下文，并用于响应转化与 Cookie 写出编码。 */
    private final Charset defaultCharset;
    /** 请求体内容解析器管理器：由建造者装配传入，装配上下文时按内容类型解析请求体。 */
    private final HttpContentParserManager contentParserManager;

    /**
     * 由建造者装配产物，编排器对外不提供公有构造入口；
     * 组件实例原样持有，不在本构造期建立或复制。
     *
     * @param builder 已收集完九组件的建造者
     */
    private RequestOrchestrator(Builder builder) {
        this.middleware = builder.middleware;
        // 微任务执行器作为内置资源按名从资源管理器获取，获取即保存到本类final字段
        this.microTaskExecutor = builder.resourceManager.getBuiltinResource(ResourceNames.MICRO_TASK_EXECUTOR, MicroTaskExecutor.class);
        this.responseMessageWriter = builder.responseMessageWriter;
        this.resultToMessageHandler = builder.resultToMessageHandler;
        this.corsHandler = new HttpCorsHandler(builder.corsConfig);
        this.exceptionHandlerManager = builder.exceptionHandlerManager;
        this.sessionManagerHolder = builder.sessionManagerHolder;
        this.defaultCharset = builder.defaultCharset;
        this.contentParserManager = builder.contentParserManager;
    }

    /**
     * 创建建造者，九组件均无默认值，须逐一配置齐备后构建。
     *
     * @return 新建造者
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 编排请求入口：使用前先自行持有请求头引用，再取起始时刻把请求提交到微任务执行器，
     * 获取资源后在任务线程内执行 {@link #doOrchestrate}；任务未受理时（资源耗尽且不允许
     * 排队、排队等待放弃或线程未能启动）不经中间件链与 CORS 处理，直接写出 HTTP 429 响应。
     * 正常与未受理两路写出均可监听时挂接完成回调打印 DEBUG 级请求日志，
     * 耗时自本入口起始时刻起算、含任务提交前的排队等待。
     * 请求头引用由本入口 retain 自持：任务执行完毕与任务未受理两种收尾
     * 均由收尾回调统一归还这一份并终止载体的请求体流，未受理路径先写出 429 再收尾；
     * 调用方的引用不受影响，由调用方自行归还。会话缺失则在本入口终止载体、
     * 归还自持引用后提交前拒收。收尾回调的必然执行使提交入口无需自行兜底归还。
     *
     * @param carrier        流式请求载体，不能为 null；请求头随载体给出，请求体以分块热流交付
     * @param connectSession 当前连接会话，不能为 null，响应经其通道写出
     * @throws NullPointerException 任一参数为 null
     */
    public void orchestrate(StreamInBoundHttpData carrier, HttpConnection connectSession) {
        Objects.requireNonNull(carrier, "carrier must not be null");
        HttpRequest head = carrier.request();
        // 使用前自行持有引用：入站处理器在本次调用返回后即归还随载体转移的那一份
        ReferenceCountUtil.retain(head);
        if (connectSession == null) {
            // 会话缺失属系统装配问题，提交前拒收：先终止载体并归还本入口自持的引用再抛出
            carrier.abort(BODY_DISCARDED);
            ReferenceCountUtil.release(head);
            throw new NullPointerException("connect session must not be null");
        }
        long startTime = System.nanoTime();
        microTaskExecutor.submit(
                () -> doOrchestrate(carrier, connectSession, startTime),
                signal -> {
                    try {
                        if (signal.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT) {
                            writeMessage(head.method().name(), head.uri(),
                                    HttpMethod.HEAD == head.method(), startTime,
                                    connectSession, toManyRequestsResponse());
                        }
                    } finally {
                        // 执行完毕与未受理两路收尾统一终止请求体流并归还本入口自持的请求头引用
                        carrier.abort(BODY_DISCARDED);
                        ReferenceCountUtil.release(head);
                    }
                });
    }

    /**
     * 在当前线程执行完整编排流程：OPTIONS 预检请求（携带 Access-Control-Request-Method）
     * 以空正文 200 携带 CORS 响应头直接应答、不进中间件链；其余请求（含非预检 OPTIONS）
     * 先装配请求消息与内容，
     * 再执行中间件链并把结果经结果转化链转化为响应消息，
     * 链执行或转化过程中抛出的异常交由 {@link ExceptionHandlerManager#handle(Throwable)}
     * 产出处理结果后再转化；正常与异常响应消息统一交 {@link HttpCorsHandler} 写入
     * CORS 头后交 {@link ResponseMessageWriter#write} 写出；CORS 头装配失败由处理器
     * 降级为不写头，不阻断写出。请求头引用由本入口使用前 retain 自持、
     * 链执行期间保持有效，在响应写出后的收尾处统一归还这一份，预检、正常与异常路径
     * 共用同一归还点；调用方的引用不受影响，由调用方自行归还。收尾同时无条件终止
     * 载体的请求体流，未被消费的分块就地释放。请求方法、URI 与来源头
     * 在流程入口快照，链执行后写 CORS 头与请求日志只读快照。
     * 写出回调在写出正常结束时以 DEBUG 级打印请求日志（方法、URI、自起点耗时、写出成败），
     * 展示与否由日志级别控制，响应被忽略的长生命周期写出不记录。
     *
     * @param carrier        流式请求载体，请求头随载体给出，请求体以分块热流交付
     * @param connectSession 当前连接会话，响应经其通道写出
     */
    public void doOrchestrate(StreamInBoundHttpData carrier, HttpConnection connectSession) {
        Objects.requireNonNull(carrier, "carrier must not be null");
        HttpRequest head = carrier.request();
        // 使用前自行持有引用，收尾只归还这一份，调用方的引用不受影响
        ReferenceCountUtil.retain(head);
        try {
            doOrchestrate(carrier, connectSession, System.nanoTime());
        } finally {
            carrier.abort(BODY_DISCARDED);
            ReferenceCountUtil.release(head);
        }
    }

    /**
     * 编排流程实体，起点时刻由调用方给定（{@link #orchestrate} 传入提交前取的时刻，
     * 使直调与经调度提交两路的耗时口径一致）。
     * 请求头在流程执行期间保持有效，引用由调用方负责持有与归还：经 {@link #orchestrate}
     * 提交时由微任务执行器的收尾回调归还自持引用，直接调用时由公开重载归还自持引用；
     * 请求体流的终止同样归调用方收尾，本方法不 retain、不释放请求头、不终止载体。
     *
     * @param carrier        流式请求载体
     * @param connectSession 当前连接会话
     * @param startTime      请求起始时刻（纳秒），请求日志耗时起算点
     */
    private void doOrchestrate(StreamInBoundHttpData carrier, HttpConnection connectSession, long startTime) {
        HttpRequest head = carrier.request();
        // 请求行、来源头与预检请求头在流程入口快照：链执行后写 CORS 头与请求日志只读快照
        String method = head.method().name();
        String uri = head.uri();
        String origin = head.headers().get(HeaderNames.ORIGIN);
        String requestedMethod = head.headers().get(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD);
        String requestedHeaders = head.headers().get(HeaderNames.ACCESS_CONTROL_REQUEST_HEADERS);
        HttpResponseMessage<?> message;
        // 仅 Fetch 定义的预检（OPTIONS 且带 Access-Control-Request-Method）由框架直接应答：
        // 客户端发出的预检不携带凭证，进链交由鉴权中间件判定会一律拒绝、使跨域请求全面失效
        if (HttpCorsHandler.isPreflight(method, requestedMethod)) {
            message = optionsResponse();
        } else {
            try {
                message = startMiddleware(carrier, connectSession);
            } catch (Throwable throwable) {
                HttpResult handled = exceptionHandlerManager.handle(throwable);
                message = resultToMessageHandler.convert(handled, defaultCharset);
            }
        }
        corsHandler.handle(method, origin, requestedMethod, requestedHeaders, message);
        writeMessage(method, uri, HttpMethod.HEAD == head.method(), startTime, connectSession, message);
    }

    /**
     * 写出响应消息并挂接请求日志：消息经响应消息写出器写出到连接上，写出回调以
     * {@link MessageWriteHandler.CallbackType#FINISHED} 结束时（写出正常结束，成功或失败）
     * 以 DEBUG 级输出方法、URI、耗时（回调时刻减起点）与写出成败；方法与地址为
     * 释放前取得的快照，回调触发时请求可能已释放，故回调不触碰请求对象。
     * 响应以 {@link MessageWriteHandler.CallbackType#IGNORE} 忽略的长生命周期写出
     * （如 SSE）无有限写出终态，不记录请求日志。
     * HEAD 请求经写出器的只写首部路径写出：状态行与消息头照常，消息体不写出。
     *
     * @param method         请求方法名快照
     * @param uri            请求 URI 快照
     * @param headRequest    请求方法是否为 HEAD
     * @param startTime      请求起始时刻（纳秒）
     * @param connectSession 当前连接会话，响应经其通道写出
     * @param message        待写出的响应消息
     */
    private void writeMessage(String method, String uri, boolean headRequest, long startTime,
                              HttpConnection connectSession, HttpResponseMessage<?> message) {
        MessageWriteHandler.Callback callback = (error, type) -> {
            if (type == MessageWriteHandler.CallbackType.FINISHED) {
                log.debug(buildRequestLogMessage(method, uri, System.nanoTime() - startTime, error == null));
            }
        };
        if (headRequest) {
            responseMessageWriter.writeHead(connectSession, message, callback, defaultCharset);
        } else {
            responseMessageWriter.write(connectSession, message, callback, defaultCharset);
        }
    }

    /**
     * 从请求头装配消息：构造期快照请求行（含按缺省字符集解码查询参数的请求目标）、
     * 把请求头集合拷贝为消息自有的可写存储，请求体内容由装配方解析产出后带入；
     * 装配返回后消息与请求头集合不再联动。
     *
     * <p>消息类按内容类型分派：内置内容对象配对应的强类型消息
     * （字符串内容配 {@link JsonRequestMessage}、
     * {@link FormRequestMessage.FormData} 配 {@link FormRequestMessage}），
     * 内容为 {@code null} 装配无体消息 {@link VoidRequestMessage}，
     * 其余内容（自定义解析器产出等）装配泛型请求消息。</p>
     *
     * @param head         请求头，不能为空
     * @param content      请求体内容，无请求体或未命中解析器时为 {@code null}
     * @param queryCharset 查询参数解码的缺省字符集，不能为空
     * @return 请求消息
     * @throws NullPointerException     当 {@code head} 或 {@code queryCharset} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 请求行的方法字面量不在标准方法范围内时抛出
     */
    public static HttpRequestMessage<?> assembleMessage(HttpRequest head, Object content, Charset queryCharset) {
        Objects.requireNonNull(head, "head can not be null");
        RequestLine requestLine = new RequestLine(HttpRequestMethod.valueOf(head.method().name()),
                new RequestTarget(head.uri(), queryCharset));
        HttpRequestMessage<?> message;
        switch (content) {
            case String jsonString -> message = new JsonRequestMessage(requestLine, jsonString);
            case FormRequestMessage.FormData formData -> message = new FormRequestMessage(requestLine, formData);
            case null -> message = new VoidRequestMessage(requestLine);
            default -> message = new HttpRequestMessage<>(requestLine, content);
        }
        for (Map.Entry<String, String> entry : head.headers()) {
            message.headers().add(entry.getKey(), entry.getValue());
        }
        return message;
    }

    /**
     * 启动中间件链：在会话管理器的会话安全作用域内完成一次请求处理——请求装配、
     * 会话初始化、链执行、Cookie 回写与会话续期均在作用域内完成，与垃圾回收的
     * 互斥由管理器在作用域内收口，作用域退出时自动释放；无共享状态的管理器实现
     * 直接透传执行回调。
     *
     * @param carrier        流式请求载体，请求头引用由提交入口统一归还，本方法内不归还
     * @param connectSession 当前连接会话
     * @return 链结果经转化与善后产出的响应消息，不为 null
     */
    private HttpResponseMessage<?> startMiddleware(StreamInBoundHttpData carrier, HttpConnection connectSession) {
        SessionManager sessionManager = sessionManagerHolder.getSessionManager();
        return sessionManager.sessionSafeScope(manager ->
                executeMiddleware(carrier, connectSession, manager));
    }

    /**
     * 在会话安全作用域内执行中间件链：上下文装配就绪后调用链头，链结果经结果转化链
     * 转化为响应消息；随后回写 Cookie，会话新建或路径变更时设置 JSESSIONID 的
     * Set-Cookie 头。请求头在链执行期间保持有效，由提交入口统一归还，
     * 本方法不归还请求头。
     * <p>内容资源的关闭与会话续期在方法退出时无条件执行：链执行与善后的任何异常
     * 都不会使内容逃过关闭。装配阶段失败的资源收口由 {@link #assembleContext}
     * 就地完成。资源释放是创建方（本编排器）的职责，请求上下文不承载释放入口。</p>
     *
     * @param carrier        流式请求载体，不能为 null；请求头引用归提交入口，本方法不归还
     * @param connectSession 当前连接会话
     * @param sessionManager 会话管理器
     * @return 链结果经转化与善后产出的响应消息，不为 null
     */
    private HttpResponseMessage<?> executeMiddleware(StreamInBoundHttpData carrier, HttpConnection connectSession,
                                                     SessionManager sessionManager) {
        HttpContext context = assembleContext(carrier, connectSession, sessionManager);
        HttpSession httpSession = context.httpSession();
        // 会话标识在链执行前快照：链内可能改写 Cookie，善后比对以装配期取值为准
        String originSessionId = context.cookies().getCookie(SessionCookieNames.JSESSIONID);
        try {
            // 执行中间件
            Object result = middleware.invoke(context);
            // 已是响应消息的返回值直接透传写出，其余交由结果转化处理器装配
            HttpResponseMessage<?> responseMessage = result instanceof HttpResponseMessage<?> directMessage
                    ? directMessage
                    : resultToMessageHandler.convert(result, defaultCharset);
            // 处理Cookie
            for (String setCookie : context.cookies().toSetCookies(defaultCharset)) {
                responseMessage.headers().add(HeaderNames.SET_COOKIE, setCookie);
            }
            // 处理session
            if (httpSession.sessionId() != null
                    && (!Objects.equals(httpSession.sessionId(), originSessionId)
                    || httpSession.pathIsUpdate())) {
                responseMessage.headers().add(HeaderNames.SET_COOKIE,
                        SessionCookieNames.JSESSIONID + "=" + httpSession.sessionId() + "; Path=" + httpSession.getPath() + "; HttpOnly");
            }
            return responseMessage;
        } finally {
            // 内容自装配成功起即由本方法负责关闭，链执行与善后的异常位置全部落在此边界内
            closeContentQuietly(context.message().content());
            httpSession.expireAt();
        }
    }

    /**
     * 装配请求上下文：初始化 Cookie 集合并读取会话标识，按内容类型把请求体分块流交给解析器
     * 产出内容对象，再连同请求头装配为请求消息（请求方式、请求头、请求地址与请求体内容），
     * 以装配产物初始化会话，连同连接会话与缺省编码装配为请求上下文。
     * <p>HEAD 请求无请求体，内容侧以未声明类型的未知内容承载，不走解析器；
     * 请求体无效（内容类型命中解析器而体解析失败）时异常在装配阶段抛出，
     * 与链内异常同径交由异常处理器处置。</p>
     * <p>装配中途失败时内容资源就地关闭，已初始化的会话同步续期收尾，异常原样外抛；
     * 装配成功后内容与会话的收尾归调用方。请求体流未在本方法内消费完时，
     * 其终止归提交入口的收尾兜底。</p>
     *
     * @param carrier        流式请求载体，不能为 null；请求头引用归提交入口，本方法不归还
     * @param connectSession 当前连接会话
     * @param sessionManager 会话管理器
     * @return 装配就绪的请求上下文，不为 null
     */
    private HttpContext assembleContext(StreamInBoundHttpData carrier, HttpConnection connectSession,
                                        SessionManager sessionManager) {
        HttpRequest head = carrier.request();
        // 初始化Cookie
        HttpCookies cookies = new DefaultHttpCookies(head.headers());
        String originSessionId = cookies.getCookie(SessionCookieNames.JSESSIONID);
        // 请求在编排器内转化为上下文的对外契约：请求体内容先就位，再连同请求头装配为请求消息；
        // HEAD 请求不携带请求体，内容留 null 装配为无体消息
        Object content = HttpMethod.HEAD == head.method()
                ? null
                : contentParserManager.parse(head, carrier.receiveBody());
        HttpSession httpSession = null;
        try {
            HttpRequestMessage<?> message = assembleMessage(head, content, defaultCharset);
            // 初始化session
            httpSession = new DefaultHttpSession(sessionManager, originSessionId);
            // 创建HttpContext对象
            return new FullHttpContext(message, httpSession, cookies, connectSession, defaultCharset);
        } catch (Throwable throwable) {
            // 装配中途失败：内容自产出起即由本方法负责关闭，已初始化的会话同步收尾
            closeContentQuietly(content);
            if (httpSession != null) {
                httpSession.expireAt();
            }
            throw throwable;
        }
    }

    /**
     * 静默关闭内容对象持有的资源：内容实现 {@link AutoCloseable}（持有解码器、直接内存或
     * 磁盘临时文件等需归还资源）时调用其 {@link AutoCloseable#close()}；关闭抛出的异常
     * 只记录不外抛，不影响请求其余环节的收尾。内容不持有资源时为空操作，重复调用无副作用。
     *
     * @param content 内容解析与装配阶段产出的内容对象，可为 null（装配在产出内容前失败），
     *                为 null 时为空操作
     */
    private void closeContentQuietly(Object content) {
        if (content instanceof AutoCloseable autoCloseable) {
            try {
                autoCloseable.close();
            } catch (Exception e) {
                log.error("Failed to close http content", e);
            }
        }
    }

    /**
     * 构建 OPTIONS 预检响应：空正文 200 字节消息，携带 text/html 内容类型
     * 以满足写出门禁，CORS 响应头由流程统一写入。
     *
     * @return 空正文的 200 字节响应消息
     */
    private ByteResponseMessage optionsResponse() {
        ByteResponseMessage message = new ByteResponseMessage(StatusLine.OK, new byte[0]);
        message.headers().set(HeaderNames.CONTENT_TYPE, "text/html;charset=utf-8");
        return message;
    }

    /**
     * 构建 HTTP 429（Too Many Requests）响应消息：任务提交未受理时写出，
     * 正文为 "too many request"，内容类型 text/plain，内容长度由写出环节按实际响应体补齐。
     *
     * @return 429 字节响应消息
     */
    private ByteResponseMessage toManyRequestsResponse() {
        ByteResponseMessage message = new ByteResponseMessage(
                StatusLine.TOO_MANY_REQUESTS, "too many request".getBytes(StandardCharsets.UTF_8));
        message.headers().set(HeaderNames.CONTENT_TYPE, "text/plain;charset=utf-8");
        return message;
    }

    /**
     * 构建请求日志文案：内容只用英文与 ASCII 字符，避免控制台编码乱码，
     * 依次为请求方法、URI、耗时与响应发送状态；耗时超过 1 毫秒（1000000 纳秒）
     * 按毫秒计，否则按微秒计，整除取商。
     *
     * @param method    请求方法名
     * @param uri       请求 URI
     * @param costNanos 执行耗时（纳秒）
     * @param isSuccess 响应是否成功发送
     * @return 渲染后的日志文案
     */
    static String buildRequestLogMessage(String method, String uri, long costNanos, boolean isSuccess) {
        String state = isSuccess ? "success" : "fail";
        if (costNanos > 1000000) {
            return method + " " + uri + " cost:" + (costNanos / 1000000) + "ms state:" + state;
        }
        return method + " " + uri + " cost:" + (costNanos / 1000) + "us state:" + state;
    }

    /**
     * {@link RequestOrchestrator} 的建造者：九个组件各一个流式配置方法，
     * 重复配置以最后一次为准；null 入参在配置方法即时拒绝，
     * 缺配在 {@link #build()} 拒绝且消息指名缺失组件。
     * {@link #build()} 可多次调用，产物互不影响。
     */
    public static class Builder {

        private Middleware middleware;
        private ResourceManager resourceManager;
        private ResponseMessageWriter responseMessageWriter;
        private ResultToMessageHandler resultToMessageHandler;
        private HttpCorsConfig corsConfig;
        private ExceptionHandlerManager exceptionHandlerManager;
        private SessionManagerHolder sessionManagerHolder;
        private Charset defaultCharset;
        private HttpContentParserManager contentParserManager;

        /** 设置中间件链链头。 */
        public Builder middleware(Middleware middleware) {
            this.middleware = Objects.requireNonNull(middleware, "middleware must not be null");
            return this;
        }

        /** 设置资源管理器，微任务执行器按 {@link ResourceNames#MICRO_TASK_EXECUTOR} 从其中获取。 */
        public Builder resourceManager(ResourceManager resourceManager) {
            this.resourceManager = Objects.requireNonNull(resourceManager, "resource manager must not be null");
            return this;
        }

        /** 设置响应消息写出器。 */
        public Builder responseMessageWriter(ResponseMessageWriter responseMessageWriter) {
            this.responseMessageWriter = Objects.requireNonNull(responseMessageWriter, "response message writer must not be null");
            return this;
        }

        /** 设置结果转化处理器。 */
        public Builder resultToMessageHandler(ResultToMessageHandler resultToMessageHandler) {
            this.resultToMessageHandler = Objects.requireNonNull(resultToMessageHandler, "result to message handler must not be null");
            return this;
        }

        /** 设置 CORS 配置。 */
        public Builder corsConfig(HttpCorsConfig corsConfig) {
            this.corsConfig = Objects.requireNonNull(corsConfig, "cors config must not be null");
            return this;
        }

        /** 设置异常处理器管理器。 */
        public Builder exceptionHandlerManager(ExceptionHandlerManager exceptionHandlerManager) {
            this.exceptionHandlerManager = Objects.requireNonNull(exceptionHandlerManager, "exception handler manager must not be null");
            return this;
        }

        /** 设置会话管理器持有者。 */
        public Builder sessionManagerHolder(SessionManagerHolder sessionManagerHolder) {
            this.sessionManagerHolder = Objects.requireNonNull(sessionManagerHolder, "session manager holder must not be null");
            return this;
        }

        /** 设置缺省字符集（装配期由 HttpConfig 判定），随请求传入上下文，并用于响应转化与 Cookie 写出编码。 */
        public Builder defaultCharset(Charset defaultCharset) {
            this.defaultCharset = Objects.requireNonNull(defaultCharset, "default charset must not be null");
            return this;
        }

        /**
         * 设置请求体内容解析器管理器，装配上下文时由它按内容类型解析请求体。
         * <p>管理器由装配方建立：以缺省字符集与自定义解析器为构造参数，自定义解析器声明的
         * 类型与内置类型冲突（或自定义之间重复声明同一类型）在管理器构造期抛出
         * {@link IllegalArgumentException}，与本建造者无关。</p>
         *
         * @param contentParserManager 内容解析器管理器，不能为 null
         */
        public Builder contentParserManager(HttpContentParserManager contentParserManager) {
            this.contentParserManager = Objects.requireNonNull(contentParserManager, "content parser manager must not be null");
            return this;
        }

        /**
         * 产出编排器：九组件逐一校验齐备后装配。
         *
         * @return 以当前收集值装配的新编排器
         * @throws NullPointerException 存在未配置的组件，消息指名缺失者
         */
        public RequestOrchestrator build() {
            Objects.requireNonNull(middleware, "middleware must not be null");
            Objects.requireNonNull(resourceManager, "resource manager must not be null");
            Objects.requireNonNull(responseMessageWriter, "response message writer must not be null");
            Objects.requireNonNull(resultToMessageHandler, "result to message handler must not be null");
            Objects.requireNonNull(corsConfig, "cors config must not be null");
            Objects.requireNonNull(exceptionHandlerManager, "exception handler manager must not be null");
            Objects.requireNonNull(sessionManagerHolder, "session manager holder must not be null");
            Objects.requireNonNull(defaultCharset, "default charset must not be null");
            Objects.requireNonNull(contentParserManager, "content parser manager must not be null");
            return new RequestOrchestrator(this);
        }
    }
}
