package top.turboweb.http.server;

import io.netty.channel.ChannelPipeline;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.concurrent.thread.BoundedMicroTaskExecutor;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.http.middleware.Middleware;
import top.turboweb.http.middleware.NoopMiddleware;
import top.turboweb.http.middleware.RouteInvokeMiddleware;
import top.turboweb.http.orchestrator.ExceptionHandlerManager;
import top.turboweb.http.orchestrator.HttpCorsConfig;
import top.turboweb.http.orchestrator.RequestOrchestrator;
import top.turboweb.http.orchestrator.ResultToMessageHandler;
import top.turboweb.http.orchestrator.parser.v2.FormContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParserManager;
import top.turboweb.http.orchestrator.parser.v2.JsonContentParserFactory;
import top.turboweb.http.orchestrator.writer.ResponseMessageWriter;
import top.turboweb.http.router.RouteHandlerManager;
import top.turboweb.http.router.RouteRegister;
import top.turboweb.http.server.channel.OrchestrationChannelHandler;
import top.turboweb.http.server.channel.SequencerChannelHandler;
import top.turboweb.http.server.config.HttpConfig;
import top.turboweb.http.session.DefaultSessionManagerHolder;
import top.turboweb.http.session.MemorySessionManager;
import top.turboweb.http.session.SessionManager;
import top.turboweb.http.session.SessionManagerHolder;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.serializer.JsonSerializer;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;
import top.turboweb.server.application.ServerApplication;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * http请求应用，服务器与业务装配逻辑之间的桥梁。
 * <p>
 * 对外只暴露 {@link #configure(ChannelPipeline)}：每条新连接建立时向pipeline尾部追加
 * 请求定序处理器（连接级新实例）与http请求调度处理器（无状态单例，跨连接复用）；
 * 出站门为服务器级处理器，由连接管道装配器装配，不经本类追加；
 * 对内通过 {@link Builder} 在构建期一次性完成请求编排器的装配：以应用自身的 json 序列化器生产
 * 路由处理器管理器、串联中间件链（业务中间件按注册顺序，在其后追加路由调用中间件为链尾）、
 * 按 {@link HttpConfig} 创建虚拟线程资源、未由调用方传入的组件补全默认实例，
 * 按九组件装定 {@link RequestOrchestrator} 后接入调度处理器。
 * <p>
 * 本实例装配完成后不再持有可变状态，可被多个worker线程并发调用。
 * <p>
 * 装配期登记的生命周期资源（装配创建的线程池执行器、传入的任务卸载执行器与应用登记的自定义资源）
 * 不在本类中逐个持有，而是统一登记进本应用持有的
 * {@link ResourceManager} 资源管理器：中间件链的销毁适配器（沿链头到链尾调用各中间件的destroy）
 * 先登记，应用登记的自定义资源随后登记，线程池执行器最后登记，关闭时由本类 {@link #close()}
 * 按登记顺序统一释放。服务器关闭时会统一触发，调用方也可对应用实例自行try-with-resources。
 *
 * <pre>{@code
 * HttpApplication application = new HttpApplication.Builder()
 *         .routeRegister(routeRegister)
 *         .config(HttpConfig.builder()
 *                 .maxInFlightResponses(16)
 *                 .sessionMaxNotUseTime(1800000)
 *                 .build())
 *         .build();
 * }</pre>
 */
public class HttpApplication implements ServerApplication {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(HttpApplication.class);

    /**
     * 请求任务虚拟线程的命名前缀，创建虚拟线程资源时透传给线程工厂
     */
    private static final String VIRTUAL_THREAD_NAME = "turboweb-http-handler";

    /**
     * 单连接在途请求数上限（来源为 {@link HttpConfig#getMaxInFlightResponses()}）：
     * 请求游标与写出游标的差值在派发时超过即断连
     */
    private final int maxInFlightResponses;

    /**
     * http请求调度处理器，构建期装配好的无状态单例（{@code @Sharable}），
     * 负责把请求转交给内部 {@link RequestOrchestrator} 执行编排流程
     */
    private final OrchestrationChannelHandler httpRequestSchedulerHandler;

    /**
     * 应用的资源管理器：装配期由 {@link Builder#build()} 创建的微任务执行器、
     * 中间件链销毁适配器等可关闭资源全部登记于此，关闭时由 {@link #close()} 统一释放，
     * 使用方按 {@link ResourceNames} 的资源名从其中获取资源
     */
    private final ResourceManager resourceManager;

    public HttpApplication(int maxInFlightResponses,
                                  OrchestrationChannelHandler httpRequestSchedulerHandler,
                                  ResourceManager resourceManager) {
        this.maxInFlightResponses = maxInFlightResponses;
        this.httpRequestSchedulerHandler = httpRequestSchedulerHandler;
        this.resourceManager = Objects.requireNonNull(resourceManager, "The resource manager must not be null");
    }

    /**
     * 创建应用建造者，各组件初始为默认值
     */
    public static Builder builder() {
        return new Builder();
    }


    /**
     * 每条新连接建立时被调用一次，向pipeline尾部追加应用级处理器。
     * 定序处理器持有连接级状态必须每次新建，调度处理器为单例直接复用
     */
    @Override
    public void configure(ChannelPipeline pipeline) {
        pipeline.addLast(new SequencerChannelHandler(maxInFlightResponses));
        pipeline.addLast(httpRequestSchedulerHandler);
        log.debug("Http application handlers assembled for connection [{}], max in-flight responses: {}",
                pipeline.channel().id().asShortText(), this.maxInFlightResponses);
    }

    /**
     * 获取本应用持有的资源管理器：装配期登记的可关闭资源在此，
     * 使用方按 {@link ResourceNames} 的资源名获取，关闭时由 {@link #close()} 统一释放
     */
    public ResourceManager getResourceManager() {
        return this.resourceManager;
    }

    /**
     * 关闭应用：释放 {@link #getResourceManager()} 中登记的全部资源，按登记顺序逐个释放，
     * 重复调用为空操作；单个资源释放失败只记录日志，不中断其余释放
     */
    @Override
    public void close() {
        this.resourceManager.free();
    }

    /**
     * 沿中间件链销毁全部中间件：自链头（哨兵）起顺序遍历收集链上的中间件，
     * 包含追加在链尾的路由调用中间件，再逐个调用 {@link Middleware#destroy()}，
     * 遍历顺序与装配期的init一致；单个中间件的销毁异常只记录日志，不中断后续中间件的销毁。
     * <p>
     * 装配期把本方法包成 {@link AutoCloseable} 登记进应用的资源作用域，
     * 因此应用关闭时它会先于各线程池执行器的关闭被执行
     *
     * @param middlewareChainHead 中间件链链头，为null时为空操作
     */
    private static void destroyMiddlewareChain(Middleware middlewareChainHead) {
        if (middlewareChainHead == null) {
            return;
        }
        List<Middleware> chain = new ArrayList<>();
        for (Middleware current = middlewareChainHead; current != null; current = current.getNext()) {
            chain.add(current);
        }
        for (Middleware middleware : chain) {
            try {
                middleware.destroy();
            } catch (Exception e) {
                log.error("Error destroying middleware: {}", middleware.getClass().getName(), e);
            }
        }
        log.info("Middleware chain destroyed, {} middleware components in total", chain.size());
    }

    /**
     * {@link HttpApplication} 的建造者：持有应用装配所需的全部组件对象
     * （业务中间件、路由登记表、异常处理器集合、session管理器、json序列化器、
     * cors配置、自定义结果转化器集合、自定义响应写出器集合、自定义内容解析器集合、任务卸载执行器），纯参数配置（串行化开关、session回收参数、
     * 虚拟线程限流参数）全部由 {@link HttpConfig} 承载；组件均带默认值，按需覆盖即可，
     * 未传入者构建时补全默认实例，装配完成的编排器组件均不可为null。
     * <p>
     * {@link #build()} 按以下顺序完成装配：
     * 以本建造者的 json 序列化器生产路由处理器管理器 -> 串联并初始化中间件链 ->
     * 按限流参数创建虚拟线程资源（启用限流走 {@link VirtualThreadMicroTaskExecutor#ofLimited}，
     * 否则走 {@link VirtualThreadMicroTaskExecutor#ofUnlimited}）-> 补全未传入的组件默认值 ->
     * 按九组件装配 {@link RequestOrchestrator} -> 装配http请求调度处理器。
     * 装配出的中间件链销毁适配器先登记、应用经 {@link #resource(String, AutoCloseable)}
     * 登记的自定义资源随后登记、线程池执行器（虚拟线程资源与任务卸载执行器，
     * 卸载执行器为传入实例时亦同）最后登记进应用的
     * {@link ResourceManager} 资源管理器，编排器与写出器管理器按 {@link ResourceNames}
     * 的资源名从管理器获取所需资源，由应用在关闭时按登记顺序统一释放。
     * <p>
     * Builder 为一次性装配载体：{@link #build()} 仅允许调用一次，重复调用在装配开始前抛出
     * {@link IllegalStateException}。
     */
    public static class Builder {

        /**
         * 业务中间件集合，按注册顺序串联成链，路由调用中间件（若挂有路由处理器管理器）在装配时追加在链尾
         */
        private final List<Middleware> middlewares = new ArrayList<>();
        /**
         * 异常处理器实例集合，按注册顺序收集，构建期以登记后的异常类型表
         * 装配成 {@link ExceptionHandlerManager}；默认为空集合
         */
        private final List<Object> exceptionHandlers = new ArrayList<>();
        /**
         * 路由登记表，传null表示无路由：装配时不生产管理器、也不创建路由调用中间件；
         * 非null时于构建期收到本建造者的 json 序列化器并生产管理器
         */
        private RouteRegister routeRegister = null;
        /**
         * session管理器，默认内存实现 {@link MemorySessionManager}，装配时与session参数打包为会话管理器持有者
         */
        private SessionManager sessionManager = new MemorySessionManager();
        /**
         * json序列化器，默认Jackson实现，用于响应体序列化与session数据转换；
         * 构建期以它装配结果转化处理器管理器，并交给路由登记表生产路由处理器管理器，
         * 使序列化侧与路由侧持有同一实例
         */
        private JsonSerializer jsonSerializer = new JacksonJsonSerializer();
        /**
         * cors配置，未传入时默认 {@link HttpCorsConfig} 的通配配置
         */
        private HttpCorsConfig corsConfig = null;
        /**
         * 自定义内容解析器工厂集合，构建期与内置的表单、JSON工厂及缺省字符集一起
         * 装配成 {@link HttpContentParserManager}；默认为空集合，此时只有内置解析器生效
         */
        private final List<HttpContentParserFactory> contentParserFactories = new ArrayList<>();
        /**
         * 应用纯参数配置（在途请求数上限、session回收参数、虚拟线程限流参数等），
         * 默认为 {@link HttpConfig} 的默认值
         */
        private HttpConfig httpConfig = HttpConfig.builder().build();
        /**
         * 任务卸载执行器，未传入时装配创建平台线程微任务执行器承载流式续流
         */
        private MicroTaskExecutor taskOffloadExecutor = null;
        /**
         * 待登记的自定义资源，按登记顺序保存；构建期在中间件链销毁适配器之后逐条登记进
         * 资源管理器，使中间件的 destroy 先于自定义资源释放
         */
        private final List<PendingResource> customResources = new ArrayList<>();
        /**
         * 一次性构建门：装配会消费注册参数并对全部中间件执行 init 与锁定，
         * 同一 Builder 只允许进入一次 {@link #build()}；重复调用在装配开始前抛出
         * {@link IllegalStateException}，第二次调用不触达任何组件
         */
        private final AtomicBoolean built = new AtomicBoolean(false);

        /**
         * 一条待构建期登记的自定义资源
         */
        private record PendingResource(String resourceName, AutoCloseable resource) {
        }

        /**
         * 按顺序登记异常处理器实例（异常统一处理链路的处理者，构建期装配成异常处理器
         * 管理器）；元素为null立即抛出 {@link NullPointerException}；处理方法按公有单异常
         * 参数签名认领，同一异常类型重复登记在构建时抛出
         */
        public Builder exceptionHandlers(Object... exceptionHandlers) {
            this.exceptionHandlers.addAll(
                    Stream.of(exceptionHandlers)
                            .peek(handler -> Objects.requireNonNull(handler, "The exception handler must not be null"))
                            .toList()
            );
            return this;
        }

        /**
         * 设置路由登记表：构建期以本建造者的 json 序列化器生产路由处理器管理器，
         * 装配时包装成路由调用中间件追加在中间件链的末端，传null表示无路由（不创建该中间件）
         */
        public Builder routeRegister(RouteRegister routeRegister) {
            this.routeRegister = routeRegister;
            return this;
        }

        /**
         * 替换session管理器，装配时与session参数打包为会话管理器持有者
         */
        public Builder sessionManager(SessionManager sessionManager) {
            Objects.requireNonNull(sessionManager, "The session manager must not be null");
            this.sessionManager = sessionManager;
            return this;
        }

        /**
         * 替换json序列化器；构建期以它装配结果转化处理器管理器，并交给路由登记表生产路由处理器管理器，
         * 因此入口的调用顺序不影响路由侧拿到的实例（生产发生在构建期）
         */
        public Builder jsonSerializer(JsonSerializer jsonSerializer) {
            Objects.requireNonNull(jsonSerializer, "The json serializer must not be null");
            this.jsonSerializer = jsonSerializer;
            return this;
        }

        /**
         * 按顺序注册业务中间件；同一个中间件类只能注册一次，重复注册在build时抛出
         * {@link IllegalStateException}
         */
        public Builder middleware(Middleware... middlewares) {
            this.middlewares.addAll(
                    Stream.of(middlewares)
                            .peek(middleware -> Objects.requireNonNull(middleware, "The middleware must not be null"))
                            .toList()
            );
            return this;
        }

        /**
         * 设置跨域配置（编排器按其对响应写出CORS头），传null立即抛出 {@link NullPointerException}
         */
        public Builder corsConfig(HttpCorsConfig corsConfig) {
            Objects.requireNonNull(corsConfig, "The cors config must not be null");
            this.corsConfig = corsConfig;
            return this;
        }

        /**
         * 按顺序注册自定义内容解析器工厂（构建期与内置的表单、JSON工厂及缺省字符集一起
         * 装配成内容解析器管理器，按请求头声明的Content-Type路由，每请求产出独占的解析器）；
         * 元素为null立即抛出 {@link NullPointerException}；声明的类型与内置工厂冲突、
         * 或多个工厂声明同一类型在构建时抛出 {@link IllegalArgumentException}
         */
        public Builder contentParserFactories(HttpContentParserFactory... contentParserFactories) {
            this.contentParserFactories.addAll(
                    Stream.of(contentParserFactories)
                            .peek(factory -> Objects.requireNonNull(factory, "The content parser factory must not be null"))
                            .toList()
            );
            return this;
        }

        /**
         * 整体替换应用纯参数配置（在途请求数上限、session回收与虚拟线程限流参数等），不能为null
         */
        public Builder config(HttpConfig config) {
            Objects.requireNonNull(config, "The HttpConfig must not be null");
            this.httpConfig = config;
            return this;
        }

        /**
         * 替换任务卸载执行器：承载流式响应写出凭据的完成任务，使流式续流脱离写出落定线程。
         * 任务体可能长时间阻塞（用户的流式产出源在续流中执行），须选用能容忍阻塞的执行器形态：
         * 阻塞集中在网络IO等待可传虚拟线程实现，磁盘IO或CPU密集宜用平台线程池；
         * 传入的执行器须保证已受理任务不丢失，拒收经凭据以 {@link java.util.concurrent.RejectedExecutionException}
         * 异常完成上报。
         * <p>
         * 传入的执行器按 {@link ResourceNames#TASK_OFFLOAD_THREAD_POOL} 登记进资源空间供写出处理器
         * 按名取用，由框架随应用关闭统一释放，应用无须自行关闭；
         * 不传入时装配创建平台线程微任务执行器，同样随应用关闭释放
         *
         * @param taskOffloadExecutor 任务卸载执行器，不能为null
         */
        public Builder taskOffloadExecutor(MicroTaskExecutor taskOffloadExecutor) {
            Objects.requireNonNull(taskOffloadExecutor, "The task offload executor must not be null");
            this.taskOffloadExecutor = taskOffloadExecutor;
            return this;
        }

        /**
         * 按名字登记自定义资源：资源进入资源管理器的自定义空间，中间件等组件经
         * {@link ResourceProvider#getResource(String)} 系查询取用，应用关闭时统一释放。
         * <p>
         * 构建期在中间件链销毁适配器之后登记，释放时先销毁中间件、再关闭自定义资源、
         * 最后关闭内置执行器。名字为空、名字重复或同一实例重复登记在构建时按
         * {@link ResourceManager.Builder#addResource(String, AutoCloseable)} 的规则拒绝。
         *
         * @param resourceName 资源名称，构建时校验不能为空
         * @param resource     自定义资源，构建时校验不能为null
         * @return 本建造者
         */
        public Builder resource(String resourceName, AutoCloseable resource) {
            customResources.add(new PendingResource(resourceName, resource));
            return this;
        }

        /**
         * 构建应用：先以本建造者的 json 序列化器生产路由处理器管理器（未挂登记表则无路由），
         * 再串联中间件链，按限流参数创建虚拟线程资源并以资源管理器托管，资源管理器就绪后
         * 按链序初始化并锁定中间件链，未传入的组件补全默认值后按九组件装配
         * 请求编排器（缺省字符集取自 {@link HttpConfig#getDefaultCharset()}，请求体背压窗口
         * 取自 {@link HttpConfig#getBodyFeedWindow()}，内容解析器管理器
         * 以同一字符集、内置的表单与JSON解析器工厂及本建造者登记的自定义工厂建立），
         * 最后装配http请求调度处理器。
         * 装配出的中间件链销毁适配器经托管通道登记、应用登记的自定义资源随后登记、创建的
         * 线程池执行器与传入的任务卸载执行器作为内置资源随构建传入资源管理器交给应用持有
         * （由框架随应用关闭统一释放），编排器按资源名从管理器的内置空间
         * 获取所需资源，响应消息写出器的写出处理器经装配期注入的资源提供者自取所需资源，
         * 由 {@link #close()} 按登记顺序释放。
         * <p>
         * 同一 Builder 仅允许构建一次，重复调用在装配开始前抛出 {@link IllegalStateException}
         *
         * @throws IllegalStateException 同一 Builder 重复调用 build()，或同一中间件类重复注册
         */
        public HttpApplication build() {
            if (!built.compareAndSet(false, true)) {
                throw new IllegalStateException("build() can only be called once on the same Builder");
            }
            log.info("Assembling http request application...");
            // 应用持有的资源管理器：装配期创建的可关闭资源与托管适配器、应用登记的自定义资源
            // 按构建时的登记顺序释放；内置资源在构建时一次性传入，排在链式登记的资源之后，
            // 使用方按ResourceNames的资源名从内置空间获取
            ResourceManager.Builder resourceBuilder = new ResourceManager.Builder();
            // 路由生产：以本建造者的json序列化器装配登记表，使路由侧与结果转化侧共用同一序列化实例
            RouteHandlerManager routeHandlerManager = this.routeRegister != null
                    ? this.routeRegister.newRouteHandlerManager(this.jsonSerializer)
                    : null;
            // 串联中间件链：链头为哑元中间件，存在路由处理器管理器时路由调用中间件追加链尾
            Middleware middlewareChain = linkMiddlewareChain(routeHandlerManager);
            // 中间件链销毁适配器以托管资源登记，保证应用关闭时中间件的destroy先于线程池的关闭执行
            resourceBuilder.addManaged(() -> destroyMiddlewareChain(middlewareChain));
            // 应用登记的自定义资源在销毁适配器之后登记，使中间件的destroy先于自定义资源释放
            for (PendingResource customResource : customResources) {
                resourceBuilder.addResource(customResource.resourceName(), customResource.resource());
            }
            // 线程池执行器作为内置资源随构建一次性传入，
            // 传入顺序即释放顺序，请求微任务执行器在任务卸载执行器之前登记
            Map<String, AutoCloseable> builtinResources = new LinkedHashMap<>();
            // 按配置限流参数创建虚拟线程资源
            VirtualThreadMicroTaskExecutor virtualThreadResource = createVirtualThreadResource();
            builtinResources.put(ResourceNames.MICRO_TASK_EXECUTOR, virtualThreadResource);
            // 任务卸载执行器承载流式响应写出凭据的完成任务，使流式续流脱离写出落定线程：
            // 未传入时以平台线程微任务执行器装配，传入的执行器原样登记；
            // 二者同为系统内置资源，由框架随应用关闭统一释放
            MicroTaskExecutor taskOffload = this.taskOffloadExecutor != null
                    ? this.taskOffloadExecutor
                    : BoundedMicroTaskExecutor.of("task-offload-micro-task");
            builtinResources.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, taskOffload);
            ResourceManager resourceManager = resourceBuilder.build(builtinResources);
            // 资源管理器就绪后初始化中间件链并锁定：init 只注入资源提供者，链结构不外泄
            initAndLockMiddlewareChain(middlewareChain, resourceManager);
            // 未传入的组件补全默认值后，按九组件装定请求编排器；线程池执行器按资源名从管理器获取
            RequestOrchestrator orchestrator = RequestOrchestrator.builder()
                    .middleware(middlewareChain)
                    .resourceManager(resourceManager)
                    .responseMessageWriter(new ResponseMessageWriter(resourceManager, List.of()))
                    .resultToMessageHandler(new ResultToMessageHandler(this.jsonSerializer))
                    .corsConfig(this.corsConfig != null
                            ? this.corsConfig
                            : HttpCorsConfig.builder().build())
                    .exceptionHandlerManager(new ExceptionHandlerManager(
                            Set.copyOf(this.exceptionHandlers), httpConfig.isShowExceptionStack()))
                    .sessionManagerHolder(createSessionManagerHolder())
                    .defaultCharset(httpConfig.getDefaultCharset())
                    .bodyFeedWindow(httpConfig.getBodyFeedWindow())
                    .contentParserManager(new HttpContentParserManager(httpConfig.getDefaultCharset(),
                            parserFactories(), resourceManager))
                    .build();
            OrchestrationChannelHandler schedulerHandler = OrchestrationChannelHandler.builder()
                    .orchestrator(orchestrator)
                    .build();
            log.info("Http request application assembled, max in-flight responses: {}", httpConfig.getMaxInFlightResponses());
            return new HttpApplication(
                    httpConfig.getMaxInFlightResponses(),
                    schedulerHandler,
                    resourceManager
            );
        }

        /**
         * 汇集内容解析器工厂：内置的表单与JSON工厂在前，本建造者登记的自定义工厂在后，
         * 供构建期装配内容解析器管理器；表单工厂的磁盘驻留阈值取自
         * {@link HttpConfig#getFormMinSize()}；类型冲突由管理器在构造期按重复注册拒绝。
         *
         * @return 内置在前、自定义在后的解析器工厂列表
         */
        private List<HttpContentParserFactory> parserFactories() {
            List<HttpContentParserFactory> factories = new ArrayList<>();
            factories.add(new FormContentParserFactory(httpConfig.getFormMinSize()));
            factories.add(new JsonContentParserFactory());
            factories.addAll(this.contentParserFactories);
            return factories;
        }

        /**
         * 装配中间件链：以哑元中间件为链头按注册顺序串联业务中间件（同一中间件类重复注册抛
         * {@link IllegalStateException}），存在路由处理器管理器时创建路由调用中间件追加在链尾，
         * 不存在则不创建；本方法只做串联，初始化与锁定由
         * {@link #initAndLockMiddlewareChain(Middleware, ResourceProvider)} 在资源管理器就绪后执行
         *
         * @param routeHandlerManager 构建期由路由登记表生产出的路由处理器管理器，为null时链尾不挂路由节点
         * @return 中间件链链头（哑元中间件）
         */
        private Middleware linkMiddlewareChain(RouteHandlerManager routeHandlerManager) {
            final Middleware head = new NoopMiddleware();
            Middleware tail = head;
            // 用Set集合，防止middleware重复
            Set<Class<? extends Middleware>> registeredMiddlewares = new HashSet<>();
            for (Middleware middleware : middlewares) {
                if (registeredMiddlewares.contains(middleware.getClass())) {
                    throw new IllegalStateException("Duplicate middleware registration: " + middleware.getClass());
                }
                tail.setNext(middleware);
                tail = middleware;
                registeredMiddlewares.add(middleware.getClass());
            }
            // 存在路由处理器管理器时，链尾追加路由调用中间件
            if (routeHandlerManager != null) {
                tail.setNext(new RouteInvokeMiddleware(routeHandlerManager));
            }
            log.info("Middleware chain linked: {} business middleware(s){}",
                    middlewares.size(), routeHandlerManager != null ? ", with route handler invoke middleware appended at the tail" : ", without a route handler manager");
            return head;
        }

        /**
         * 按链序执行各中间件的初始化并锁定：初始化只注入资源提供者（内置资源按
         * {@link ResourceNames} 取用，应用登记的自定义资源按名或按类型取用），不暴露链结构；
         * 随后锁定全部中间件，链不可再改
         *
         * @param head             中间件链链头
         * @param resourceProvider 资源提供者，只读查询视图
         */
        private void initAndLockMiddlewareChain(Middleware head, ResourceProvider resourceProvider) {
            // 执行所有中间件的初始化操作
            Middleware next = head;
            while (next != null) {
                next.init(resourceProvider);
                next = next.getNext();
            }
            // 锁定所有的中间件
            next = head;
            while (next != null) {
                next.lockMiddleware();
                next = next.getNext();
            }
            log.info("Middleware chain initialized and locked: {} business middleware(s)", middlewares.size());
        }

        /**
         * 按 {@link HttpConfig} 的限流参数创建虚拟线程资源：启用限流时以限流数量、最大挂起数、
         * 最大挂起时间走 {@link VirtualThreadMicroTaskExecutor#ofLimited}（非公平抢占），
         * 未启用时走 {@link VirtualThreadMicroTaskExecutor#ofUnlimited} 直通执行
         *
         * @return 虚拟线程资源
         */
        private VirtualThreadMicroTaskExecutor createVirtualThreadResource() {
            if (httpConfig.isEnableHttpSchedulerLimit()) {
                log.info("Virtual thread limit enabled: limit count {}, max suspended threads {}, suspend timeout {} ms",
                        httpConfig.getHttpSchedulerLimitCount(),
                        httpConfig.getHttpSchedulerLimitCacheThread(),
                        httpConfig.getHttpSchedulerLimitTimeout());
                return VirtualThreadMicroTaskExecutor.ofLimited(
                        httpConfig.getHttpSchedulerLimitCount(),
                        httpConfig.getHttpSchedulerLimitCacheThread(),
                        httpConfig.getHttpSchedulerLimitTimeout(),
                        VIRTUAL_THREAD_NAME,
                        false);
            }
            log.info("Virtual thread limit disabled, request tasks execute directly in newly created virtual threads");
            return VirtualThreadMicroTaskExecutor.ofUnlimited(VIRTUAL_THREAD_NAME);
        }

        /**
         * 创建session管理器持有者：以注册的session管理器与 {@link HttpConfig} 的session参数打包
         *
         * @return 会话管理器持有者
         */
        private SessionManagerHolder createSessionManagerHolder() {
            SessionManagerHolder sessionManagerHolder = new DefaultSessionManagerHolder(
                    this.sessionManager,
                    httpConfig.getSessionCheckTime(),
                    httpConfig.getSessionMaxNotUseTime(),
                    httpConfig.getSessionCheckThreshold());
            log.info("Session manager assembled: {}, check interval {} ms, max inactive time {} ms, check threshold {}",
                    this.sessionManager.getClass().getSimpleName(),
                    httpConfig.getSessionCheckTime(),
                    httpConfig.getSessionMaxNotUseTime(),
                    httpConfig.getSessionCheckThreshold());
            return sessionManagerHolder;
        }

    }

}
