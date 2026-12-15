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
import top.turboweb.http.orchestrator.parser.HttpBodyFeed;
import top.turboweb.http.orchestrator.parser.HttpContentParser;
import top.turboweb.http.orchestrator.parser.HttpContentParserManager;
import top.turboweb.http.orchestrator.parser.VoidContentParser;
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
import java.util.concurrent.CompletionException;

/**
 * 请求编排器：以建造者装配九个协作组件——中间件链、微任务执行器、
 * 响应消息写出器、结果转化处理器管理器、cors 配置、异常处理器管理器、
 * 会话管理器持有者、缺省字符集与请求体内容解析器管理器
 * （{@link HttpContentParserManager}，由装配方按缺省字符集与解析器工厂建立后传入）。
 * <p>
 * 组件全部 final、构造后不可变更；非空契约两级拒收：
 * 建造者配置方法对 null 入参即时拒绝，{@link Builder#build()} 对缺配组件拒绝并指名。
 * 写出侧资源由响应消息写出器的写出处理器经装配期注入的资源提供者自取，本类不承载其生命周期；
 * 微任务执行器、中间件链与会话管理器持有者仅持有、不负责其生命周期。
 * </p>
 * <p>
 * 已实现的流程：{@link #orchestrate} 在调用线程内按内容类型为本次请求建立解析器并
 * 立即订阅请求体分块热流，喂入桥以滑动窗口背压逐块交付（窗口装配期可配，
 * 缺省 {@link HttpBodyFeed#DEFAULT_WINDOW} 份交付）、收齐收口产出内容对象，
 * 内容就位（或请求体失败）后再把请求提交到微任务执行器交接；
 * 任务未受理（资源耗尽、排队放弃或线程未能启动）时直接写出 HTTP 429 响应。
 * HEAD、预检与类型未命中的请求不建立解析器、不订阅请求体，内容留空直接交接。
 * {@link #doOrchestrate} 在任务线程内执行完整编排——OPTIONS 预检（携带
 * Access-Control-Request-Method）不进中间件链、直接以空正文 200 携带 CORS 响应头应答；
 * 其余请求（含非预检 OPTIONS）把已就位的内容连同请求头装配为上下文消息，
 * 随后执行中间件链并经结果转化链产出响应消息，
 * 过程中抛出的异常交由异常处理器管理器产出处理结果后转化，响应消息统一经
 * {@link HttpCorsHandler} 写入 CORS 头后写出。
 * 请求以流式载体传入：请求头随载体给出，请求体以分块热流交付；订阅与喂入在调用线程
 * 非阻塞驱动，解码由解析器内部卸载执行器承载，任务线程只在内容就位后承载中间件链，
 * 不在请求体收集期间阻塞占用。{@link #doOrchestrate} 的公开重载为同步驱动变体，
 * 在调用线程内阻塞喂入取内容后执行同一编排流程，供直调与测试使用。
 * 解析器自创建起由编排器负责销毁，销毁统一落在提交边界收尾：异步路为微任务执行器的
 * 收尾回调、同步路为公开重载的收尾，任务体内任何位置的异常都不使解析器逃过销毁，
 * 解码状态与在途资源经其收口，产出的内容视图不背负释放义务。
 * 两个入口都在使用前自行持有请求头引用、用完归还自己持有的那一份，
 * 不触碰调用方的引用：经 {@link #orchestrate} 提交时先 retain 自持，再由微任务执行器的
 * 收尾回调在每次提交的收尾处统一销毁解析器并归还——任务执行完毕与任务未受理两种收尾
 * 必然触发且仅触发一次，未受理路径在回调内销毁后写出 429 再归还；直接调用
 * {@link #doOrchestrate} 时同理，在响应写出后的收尾处销毁解析器并归还自持引用。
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
    /** 请求体内容解析器管理器：由建造者装配传入，按内容类型为每请求产出独占的解析器。 */
    private final HttpContentParserManager contentParserManager;
    /** 请求体喂入桥：装配期按背压窗口建立，无每请求状态，跨请求共享。 */
    private final HttpBodyFeed bodyFeed;

    /**
     * 由建造者装配产物，编排器对外不提供公有构造入口；
     * 组件实例原样持有，CORS 处理器与喂入桥按建造者配置在本构造期建立。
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
        this.bodyFeed = new HttpBodyFeed(builder.bodyFeedWindow);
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
     * 编排请求入口：使用前先自行持有请求头引用，再取起始时刻，在调用线程内按内容类型
     * 建立解析器并立即订阅请求体分块热流；喂入桥以装配期配置的窗口背压逐块交付、收齐收口，
     * 内容就位（或请求体失败）后把请求提交到微任务执行器交接，在任务线程内执行
     * {@link #doOrchestrate}。HEAD、预检与类型未命中的请求不建立解析器、不订阅请求体，
     * 内容留空直接交接。任务未受理时（资源耗尽且不允许排队、排队等待放弃或线程未能启动）
     * 不经中间件链与 CORS 处理，直接写出 HTTP 429 响应。
     * 正常与未受理两路写出均可监听时挂接完成回调打印 DEBUG 级请求日志，
     * 耗时自本入口起始时刻起算、含请求体收集与任务提交前的排队等待。
     * 请求头引用由本入口 retain 自持：任务执行完毕与任务未受理两种收尾
     * 均由收尾回调统一销毁解析器、归还这一份并终止载体的请求体流；
     * 调用方的引用不受影响，由调用方自行归还。会话缺失则在本入口终止载体、
     * 归还自持引用后提交前拒收。收尾回调的必然执行使提交入口无需自行兜底归还。
     * 本方法不阻塞调用线程：订阅建立后即返回，内容落定与交接在解析器内部工作线程
     * 或请求体交付线程的回调内发生。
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
        HttpContentParser parser = routeParser(head);
        if (parser == null) {
            // HEAD、预检或类型未命中：不订阅请求体，内容留空直接交接
            handoff(carrier, connectSession, startTime, null, null, null);
            return;
        }
        // 订阅在调用线程建立，内容凭据落定后再交接请求，任务线程不在请求体收集期间阻塞
        bodyFeed.feedAsync(parser, carrier.receiveBody()).whenComplete((content, failure) ->
                handoff(carrier, connectSession, startTime, content, failure, parser));
    }

    /**
     * 内容就位后把请求交接给微任务执行器：任务线程内执行完整编排流程，
     * 收尾回调统一销毁解析器、终止请求体流并归还编排入口自持的请求头引用。
     * 解析器归提交边界所有：执行完毕与任务未受理两种收尾都恰好销毁一次，
     * 任务体内任何位置的异常都不使解析器逃过销毁；任务未受理时销毁后写出 429，
     * 随后与执行完毕路径共用同一收尾。
     *
     * @param carrier        流式请求载体
     * @param connectSession 当前连接会话
     * @param startTime      请求起始时刻（纳秒）
     * @param content        已就位的请求体内容，无内容时为 null
     * @param bodyFailure    请求体收集失败原因，成功时为 null
     * @param parser         本次请求独占的解析器，HEAD、预检或类型未命中时为 null
     */
    private void handoff(StreamInBoundHttpData carrier, HttpConnection connectSession, long startTime,
                         Object content, Throwable bodyFailure, HttpContentParser parser) {
        HttpRequest head = carrier.request();
        microTaskExecutor.submit(
                () -> doOrchestrate(carrier, connectSession, startTime, content, bodyFailure),
                signal -> {
                    try {
                        // 解析器归提交边界销毁：执行完毕与未受理两路收尾都恰好销毁一次，
                        // 任务体内任何位置的异常都不使解析器逃过销毁
                        destroyParserQuietly(parser);
                        if (signal.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT) {
                            // 任务未执行，不经中间件链与 CORS 处理，销毁后直接写出 429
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
     * 按请求头为本次请求路由解析器：HEAD 不携带请求体、预检由框架直接应答，
     * 二者与类型未命中同径不建立解析器；其余请求按内容类型取每请求独占的解析器，
     * 降级为空内容解析器时视同未命中。
     *
     * @param head 请求头
     * @return 本次请求独占的解析器，HEAD、预检或类型未命中时为 null
     */
    private HttpContentParser routeParser(HttpRequest head) {
        if (HttpMethod.HEAD == head.method()) {
            return null;
        }
        if (HttpCorsHandler.isPreflight(head.method().name(),
                head.headers().get(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD))) {
            return null;
        }
        HttpContentParser routed = contentParserManager.newParser(head);
        return routed == VoidContentParser.INSTANCE ? null : routed;
    }

    /**
     * 同步驱动变体：在当前线程内阻塞喂入请求体取内容，再执行完整编排流程。
     * OPTIONS 预检请求（携带 Access-Control-Request-Method）以空正文 200 携带 CORS
     * 响应头直接应答、不进中间件链；HEAD 与类型未命中不订阅请求体、内容留空；
     * 其余请求（含非预检 OPTIONS）先按内容类型建立解析器、经喂入桥阻塞取内容，
     * 再装配请求消息与上下文，执行中间件链并把结果经结果转化链转化为响应消息，
     * 链执行或转化过程中抛出的异常交由 {@link ExceptionHandlerManager#handle(Throwable)}
     * 产出处理结果后再转化；正常与异常响应消息统一交 {@link HttpCorsHandler} 写入
     * CORS 头后交 {@link ResponseMessageWriter#write} 写出；CORS 头装配失败由处理器
     * 降级为不写头，不阻断写出。请求头引用由本入口使用前 retain 自持、
     * 链执行期间保持有效，在响应写出后的收尾处统一归还这一份，预检、正常与异常路径
     * 共用同一归还点；调用方的引用不受影响，由调用方自行归还。解析器归本入口收尾
     * 统一销毁，流程内任何位置的异常都不使其逃过销毁。收尾同时无条件终止
     * 载体的请求体流，未被消费的分块就地释放。请求方法、URI 与来源头
     * 在流程入口快照，链执行后写 CORS 头与请求日志只读快照。
     * 写出回调在写出正常结束时以 DEBUG 级打印请求日志（方法、URI、自起点耗时、写出成败），
     * 展示与否由日志级别控制，响应被忽略的长生命周期写出不记录。
     * 本方法在调用线程阻塞等待请求体收齐，须在允许阻塞的线程上调用，
     * 不得在请求体交付线程或 eventLoop 线程上调用；生产入口 {@link #orchestrate}
     * 以订阅驱动、不阻塞调用线程。
     *
     * @param carrier        流式请求载体，请求头随载体给出，请求体以分块热流交付
     * @param connectSession 当前连接会话，响应经其通道写出
     */
    public void doOrchestrate(StreamInBoundHttpData carrier, HttpConnection connectSession) {
        Objects.requireNonNull(carrier, "carrier must not be null");
        HttpRequest head = carrier.request();
        // 使用前自行持有引用，收尾只归还这一份，调用方的引用不受影响
        ReferenceCountUtil.retain(head);
        HttpContentParser parser = null;
        try {
            parser = routeParser(head);
            Object content = null;
            Throwable bodyFailure = null;
            if (parser != null) {
                try {
                    content = bodyFeed.feed(parser, carrier.receiveBody());
                } catch (Throwable failure) {
                    // 请求体收集失败：原因带入编排流程，由异常处理器按类型匹配产出响应
                    bodyFailure = failure;
                }
            }
            doOrchestrate(carrier, connectSession, System.nanoTime(), content, bodyFailure);
        } finally {
            // 解析器归本入口收尾销毁：同步驱动变体的提交边界，与异步收尾回调同语义
            destroyParserQuietly(parser);
            carrier.abort(BODY_DISCARDED);
            ReferenceCountUtil.release(head);
        }
    }

    /**
     * 编排流程实体，起点时刻与请求体内容由调用方给定（{@link #orchestrate} 传入订阅前取的
     * 时刻与喂入桥产出的内容，使直调与经调度提交两路的耗时口径一致）。
     * 请求头在流程执行期间保持有效，引用由调用方负责持有与归还：经 {@link #orchestrate}
     * 提交时由微任务执行器的收尾回调归还自持引用，直接调用时由公开重载归还自持引用；
     * 请求体流的终止与解析器的销毁同样归调用方的提交边界收尾，
     * 本方法不 retain、不释放请求头、不终止载体、不销毁解析器。
     * 请求体收集失败时原因经 {@code bodyFailure} 带入，在中间件链边界内抛出，
     * 由异常处理器按类型匹配产出响应。
     *
     * @param carrier        流式请求载体
     * @param connectSession 当前连接会话
     * @param startTime      请求起始时刻（纳秒），请求日志耗时起算点
     * @param content        已就位的请求体内容，无内容时为 null
     * @param bodyFailure    请求体收集失败原因，成功时为 null
     */
    private void doOrchestrate(StreamInBoundHttpData carrier, HttpConnection connectSession, long startTime,
                               Object content, Throwable bodyFailure) {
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
                message = startMiddleware(carrier, connectSession, content, bodyFailure);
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
     * @param content        已就位的请求体内容，无内容时为 null
     * @param bodyFailure    请求体收集失败原因，成功时为 null
     * @return 链结果经转化与善后产出的响应消息，不为 null
     */
    private HttpResponseMessage<?> startMiddleware(StreamInBoundHttpData carrier, HttpConnection connectSession,
                                                   Object content, Throwable bodyFailure) {
        SessionManager sessionManager = sessionManagerHolder.getSessionManager();
        return sessionManager.sessionSafeScope(manager ->
                executeMiddleware(carrier, connectSession, manager, content, bodyFailure));
    }

    /**
     * 在会话安全作用域内执行中间件链：请求体内容已由喂入桥就位，请求体收集失败时
     * 原因在链边界内抛出、与链内异常同径交由异常处理器处置；内容就位时装配上下文，
     * 上下文装配就绪后调用链头，链结果经结果转化链转化为响应消息；随后回写 Cookie，
     * 会话新建或路径变更时设置 JSESSIONID 的 Set-Cookie 头。请求头在链执行期间保持有效，
     * 由提交入口统一归还，本方法不归还请求头。
     * <p>会话续期在方法退出时无条件执行：链执行与善后的任何异常都不会使会话逃过续期。
     * 装配阶段失败的会话收口由 {@link #assembleContext} 就地完成。
     * 解析器销毁归提交边界收尾（微任务执行器收尾回调或同步重载收尾），本方法不销毁；
     * 资源释放是创建方（本编排器）的职责，请求上下文不承载释放入口。</p>
     *
     * @param carrier        流式请求载体，不能为 null；请求头引用归提交入口，本方法不归还
     * @param connectSession 当前连接会话
     * @param sessionManager 会话管理器
     * @param content        已就位的请求体内容，无内容时为 null
     * @param bodyFailure    请求体收集失败原因，成功时为 null
     * @return 链结果经转化与善后产出的响应消息，不为 null
     */
    private HttpResponseMessage<?> executeMiddleware(StreamInBoundHttpData carrier, HttpConnection connectSession,
                                                     SessionManager sessionManager, Object content,
                                                     Throwable bodyFailure) {
        HttpContext context = null;
        try {
            if (bodyFailure != null) {
                // 请求体收集失败：按原始类型外抛，受检异常保留完成异常包裹，供异常处理器按类型匹配
                if (bodyFailure instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                if (bodyFailure instanceof Error error) {
                    throw error;
                }
                throw new CompletionException(bodyFailure);
            }
            context = assembleContext(carrier, connectSession, sessionManager, content);
            HttpSession httpSession = context.httpSession();
            // 会话标识在链执行前快照：链内可能改写 Cookie，善后比对以装配期取值为准
            String originSessionId = context.cookies().getCookie(SessionCookieNames.JSESSIONID);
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
            // 会话续期无条件执行，链执行与善后的异常位置全部落在此边界内
            if (context != null) {
                context.httpSession().expireAt();
            }
        }
    }

    /**
     * 装配请求上下文：初始化 Cookie 集合并读取会话标识，把已就位的请求体内容连同请求头
     * 装配为请求消息（请求方式、请求头、请求地址与请求体内容），以装配产物初始化会话，
     * 连同连接会话与缺省编码装配为请求上下文。
     * <p>内容为 null（HEAD、预检或类型未命中）时装配为无体消息；请求体收集失败不进入
     * 本方法，由 {@link #executeMiddleware} 在链边界内抛出。</p>
     * <p>装配中途失败时已初始化的会话同步续期收尾，异常原样外抛；解析器销毁归
     * 提交边界收尾。装配成功后解析器与会话的收尾归调用方。</p>
     *
     * @param carrier        流式请求载体，不能为 null；请求头引用归提交入口，本方法不归还
     * @param connectSession 当前连接会话
     * @param sessionManager 会话管理器
     * @param content        已就位的请求体内容，无内容时为 null
     * @return 装配就绪的请求上下文，不为 null
     */
    private HttpContext assembleContext(StreamInBoundHttpData carrier, HttpConnection connectSession,
                                        SessionManager sessionManager, Object content) {
        HttpRequest head = carrier.request();
        // 初始化Cookie
        HttpCookies cookies = new DefaultHttpCookies(head.headers());
        String originSessionId = cookies.getCookie(SessionCookieNames.JSESSIONID);
        HttpSession httpSession = null;
        try {
            HttpRequestMessage<?> message = assembleMessage(head, content, defaultCharset);
            // 初始化session
            httpSession = new DefaultHttpSession(sessionManager, originSessionId);
            // 创建HttpContext对象
            return new FullHttpContext(message, httpSession, cookies, connectSession, defaultCharset);
        } catch (Throwable throwable) {
            // 装配中途失败：已初始化的会话同步收尾，解析器销毁归提交边界收尾
            if (httpSession != null) {
                httpSession.expireAt();
            }
            throw throwable;
        }
    }

    /**
     * 静默销毁解析器持有的资源：调用 {@link HttpContentParser#destroy()} 丢弃解码状态与
     * 在途资源并落定在途凭据；销毁抛出的异常只记录不外抛，不影响请求其余环节的收尾。
     * 解析器为 null（HEAD 或类型未命中）时为空操作，销毁幂等使重复调用无副作用。
     *
     * @param parser 本次请求的内容解析器，可为 null，为 null 时为空操作
     */
    private void destroyParserQuietly(HttpContentParser parser) {
        if (parser == null) {
            return;
        }
        try {
            parser.destroy();
        } catch (Exception e) {
            log.error("Failed to destroy http content parser", e);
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
     * 另提供可选的请求体背压窗口配置（缺省 {@link HttpBodyFeed#DEFAULT_WINDOW}）；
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
        private int bodyFeedWindow = HttpBodyFeed.DEFAULT_WINDOW;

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
         * 设置请求体内容解析器管理器，装配上下文时由它按内容类型为每请求产出解析器。
         * <p>管理器由装配方建立：以缺省字符集与解析器工厂列表为构造参数，多个工厂
         * 声明同一内容类型在管理器构造期抛出 {@link IllegalArgumentException}，
         * 与本建造者无关。</p>
         *
         * @param contentParserManager 内容解析器管理器，不能为 null
         */
        public Builder contentParserManager(HttpContentParserManager contentParserManager) {
            this.contentParserManager = Objects.requireNonNull(contentParserManager, "content parser manager must not be null");
            return this;
        }

        /**
         * 设置请求体喂入的背压窗口（交付份数）：订阅时请求窗口份，每份消化凭据
         * 正常完成后补订一份，始终有窗口份交付在途；窗口 1 退化为停等。
         * 可选配置，缺省 {@link HttpBodyFeed#DEFAULT_WINDOW}。
         *
         * @param bodyFeedWindow 背压窗口，不小于 1
         * @throws IllegalArgumentException 当窗口小于 1 时抛出
         */
        public Builder bodyFeedWindow(int bodyFeedWindow) {
            if (bodyFeedWindow < 1) {
                throw new IllegalArgumentException("body feed window must be at least 1");
            }
            this.bodyFeedWindow = bodyFeedWindow;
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
