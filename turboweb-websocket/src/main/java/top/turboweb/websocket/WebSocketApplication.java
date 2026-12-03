package top.turboweb.websocket;

import io.netty.channel.ChannelPipeline;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.concurrent.thread.ForkJoinMicroTaskExecutor;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.server.application.ServerApplication;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * websocket应用，服务器与业务装配逻辑之间的桥梁。
 * <p>
 * 对外只暴露 {@link #configure(ChannelPipeline)}：每条新连接建立时向pipeline尾部追加
 * websocket初始化处理器（无状态单例，跨连接复用；握手时由它动态追加协议处理器与
 * websocket分发处理器，连接级处理器由初始化handler在升级时自行装配）；
 * 对内通过 {@link Builder} 在构建期一次性完成路径表达式、业务处理器与消息处理线程模型的校验与装配。
 * <p>
 * 本实例装配完成后不再持有可变状态，可被多个worker线程并发调用。
 * 注册时须排在http应用之后。
 * <p>
 * 装配期唯一需要回收的资源是消息处理微任务执行器：本类只持有 {@link MicroTaskExecutor}
 * 抽象引用，具体实现由 {@link Builder} 决定（工作窃取模式下为本应用私有的隔离任务池，
 * 默认为非受限虚拟线程执行器，其close为空操作无资源可回收）；
 * 关闭时由本类 {@link #close()} 释放，服务器关闭时会统一触发，
 * 调用方也可对应用实例自行try-with-resources。
 *
 * <pre>{@code
 * WebSocketApplication application = new WebSocketApplication.Builder()
 *         .path("/ws/.*")
 *         .handler(myWebSocketHandler)
 *         .build();
 * }</pre>
 */
public class WebSocketApplication implements ServerApplication {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(WebSocketApplication.class);

    /**
     * websocket初始化handler，构建期装配好的无状态单例（{@code @Sharable}），
     * 负责接收升级协议请求完成websocket协议升级，内部持有websocket分发处理器
     */
    private final WebSocketInitChannelHandler webSocketInitHandler;

    /**
     * 消息处理微任务执行器，{@link Builder#build()} 按线程模型装配并持有，
     * 关闭时由 {@link #close()} 回收
     */
    private final MicroTaskExecutor microTaskExecutor;

    /**
     * 关闭状态：已关闭即置位，保证重复关闭为空操作、执行器至多被回收一次
     */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * 构造应用：初始化处理器与消息处理微任务执行器均必填，
     * 执行器的具体实现由装配方决定，本类只依赖 {@link MicroTaskExecutor} 抽象
     *
     * @param webSocketInitHandler websocket初始化处理器，不能为null
     * @param microTaskExecutor    消息处理微任务执行器，不能为null
     * @throws NullPointerException 初始化处理器或执行器为null
     */
    public WebSocketApplication(WebSocketInitChannelHandler webSocketInitHandler, MicroTaskExecutor microTaskExecutor) {
        this.webSocketInitHandler = Objects.requireNonNull(webSocketInitHandler, "The websocket init handler must not be null");
        this.microTaskExecutor = Objects.requireNonNull(microTaskExecutor, "The micro task executor must not be null");
    }

    /**
     * 关闭应用：回收装配期持有的消息处理微任务执行器，
     * 重复调用为空操作；执行器释放失败只记录日志，不影响关闭完成
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            microTaskExecutor.close();
        } catch (Exception err) {
            log.error("Failed to close websocket micro task executor", err);
        }
        log.info("Websocket application closed");
    }

    /**
     * 每条新连接建立时被调用一次，向pipeline尾部追加应用级处理器。
     * 初始化handler为单例直接复用，握手匹配后的连接级处理器由其动态装配
     */
    @Override
    public void configure(ChannelPipeline pipeline) {
        pipeline.addLast(webSocketInitHandler);
        log.debug("Websocket application handlers assembled for connection [{}]",
                pipeline.channel().id().asShortText());
    }

    /**
     * {@link WebSocketApplication} 的建造者：持有应用装配所需的全部组件对象
     * （websocket路径表达式与业务处理器），纯参数配置（消息处理线程模型）为可选项，
     * 默认使用非受限虚拟线程微任务执行器处理websocket消息，可经 {@link #useForkJoin()}
     * 改用工作窃取微任务执行器，链式方法校验非法参数立即抛出
     * {@link IllegalArgumentException}。
     * <p>
     * {@link #build()} 完成校验后按线程模型创建消息处理微任务执行器与
     * {@link WebSocketInitChannelHandler} 单例，一并装配进应用实例；
     * 工作窃取执行器由应用实例直接持有，应用关闭时回收。
     */
    public static class Builder {

        /**
         * 消息处理微任务的线程命名，虚拟线程名称与工作窃取执行器的工作线程名前缀共用
         */
        private static final String MICRO_TASK_THREAD_NAME = "turboweb-websocket-handler";

        /**
         * websocket处理的路径表达式，不能为空
         */
        private String websocketPath = null;
        /**
         * websocket业务处理器，不能为null
         */
        private WebSocketHandler webSocketHandler = null;
        /**
         * 是否启用工作窃取微任务执行器，默认不启用（websocket消息由非受限虚拟线程微任务执行器处理）
         */
        private boolean useForkJoin = false;
        /**
         * 工作窃取执行器的线程数，0表示取默认并行度
         */
        private int forkJoinThreadNum = 0;
        /**
         * 单条入站消息在聚合后允许的最大字节数，默认10MB
         */
        private int maxMessageContentLength = WebSocketInitChannelHandler.DEFAULT_MAX_MESSAGE_CONTENT_LENGTH;

        /**
         * 设置websocket处理的路径表达式（uri按正则匹配），为空立即抛出 {@link IllegalArgumentException}
         */
        public Builder path(String websocketPath) {
            if (websocketPath == null || websocketPath.isBlank()) {
                throw new IllegalArgumentException("websocketPath can not be blank");
            }
            this.websocketPath = websocketPath;
            return this;
        }

        /**
         * 设置websocket业务处理器（onOpen/onText/onBinary/onPong/onClose回调），为null立即抛出
         * {@link NullPointerException}
         */
        public Builder handler(WebSocketHandler webSocketHandler) {
            this.webSocketHandler = Objects.requireNonNull(webSocketHandler, "webSocketHandler must not be null");
            return this;
        }

        /**
         * 启用工作窃取微任务执行器处理websocket消息，线程数取默认并行度；
         * 执行器为本应用私有的隔离任务池，应用关闭时回收
         */
        public Builder useForkJoin() {
            this.useForkJoin = true;
            return this;
        }

        /**
         * 启用工作窃取微任务执行器处理websocket消息并指定线程数；
         * 线程数必须大于0，否则立即抛出 {@link IllegalArgumentException}
         */
        public Builder useForkJoin(int forkJoinThreadNum) {
            if (forkJoinThreadNum <= 0) {
                throw new IllegalArgumentException("forkJoinThreadNum must be greater than 0");
            }
            this.forkJoinThreadNum = forkJoinThreadNum;
            this.useForkJoin = true;
            return this;
        }

        /**
         * 设置单条入站消息在聚合后允许的最大字节数，超过该值的消息不作回调并关闭连接；
         * 必须大于0，否则立即抛出 {@link IllegalArgumentException}
         */
        public Builder maxMessageContentLength(int maxMessageContentLength) {
            if (maxMessageContentLength <= 0) {
                throw new IllegalArgumentException("maxMessageContentLength must be greater than 0");
            }
            this.maxMessageContentLength = maxMessageContentLength;
            return this;
        }

        /**
         * 构建应用：校验路径表达式与业务处理器均已配置，按线程模型创建消息处理微任务执行器
         * （启用工作窃取时为本应用私有的隔离执行器，否则为非受限虚拟线程执行器），
         * 装配 {@link WebSocketInitChannelHandler} 单例后一并装配进应用实例；
         * 工作窃取执行器由应用实例直接持有，应用关闭时回收
         */
        public WebSocketApplication build() {
            log.info("Assembling websocket application...");
            if (websocketPath == null || websocketPath.isBlank()) {
                throw new IllegalArgumentException("websocketPath can not be blank");
            }
            Objects.requireNonNull(webSocketHandler, "webSocketHandler can not be null");
            MicroTaskExecutor microTaskExecutor;
            if (useForkJoin) {
                microTaskExecutor = forkJoinThreadNum > 0
                        ? ForkJoinMicroTaskExecutor.ofIsolated(MICRO_TASK_THREAD_NAME, forkJoinThreadNum)
                        : ForkJoinMicroTaskExecutor.ofIsolated(MICRO_TASK_THREAD_NAME);
                if (forkJoinThreadNum > 0) {
                    log.info("Websocket message thread model: ForkJoinMicroTaskExecutor with {} threads", forkJoinThreadNum);
                } else {
                    log.info("Websocket message thread model: ForkJoinMicroTaskExecutor with default parallelism");
                }
            } else {
                microTaskExecutor = VirtualThreadMicroTaskExecutor.ofUnlimited(MICRO_TASK_THREAD_NAME);
                log.info("Websocket message thread model: unlimited virtual threads");
            }
            WebSocketInitChannelHandler webSocketInitHandler = WebSocketInitChannelHandler.builder()
                    .websocketPath(websocketPath)
                    .webSocketHandler(webSocketHandler)
                    .microTaskExecutor(microTaskExecutor)
                    .maxMessageContentLength(maxMessageContentLength)
                    .build();
            log.info("Websocket application assembled, path pattern {}", websocketPath);
            return new WebSocketApplication(webSocketInitHandler, microTaskExecutor);
        }

    }
}
