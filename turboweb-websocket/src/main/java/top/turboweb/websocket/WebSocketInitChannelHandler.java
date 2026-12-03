package top.turboweb.websocket;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.server.application.ChannelAttributeKeys;

import java.util.Objects;

/**
 * websocket初始化handler（不可变）。
 * <p>
 * pipeline中独立的后置handler实现：
 * 接收入站的http请求，本handler完成websocket的协议升级：
 * <ul>
 *     <li>websocket升级协议请求（GET方法、Connection头包含upgrade且Upgrade为websocket）且uri匹配路径表达式：
 *     向pipeline追加 {@link WebSocketServerProtocolHandler}、{@link WebSocketFrameAggregator} 与
 *     {@link WebSocketChannelHandler}，完成websocket的协议升级；</li>
 *     <li>其余请求（普通http误转发、其他升级协议、路径不匹配的websocket升级）：本handler不处理，
 *     retain后继续向后转发，由pipeline后续处理器决定。</li>
 * </ul>
 * websocket处理器经建造者模式装配，装配方可注入 {@link MicroTaskExecutor}，
 * 未注入时默认使用非受限虚拟线程微任务执行器。
 * 本处理器标注了 {@link ChannelHandler.Sharable}，无连接级状态，作为单例由
 * {@link WebSocketApplication} 装配并跨channel复用。
 *
 * <pre>{@code
 * WebSocketInitChannelHandler webSocketInitHandler = WebSocketInitChannelHandler.builder()
 *         .websocketPath("/ws/.*")
 *         .webSocketHandler(myWebSocketHandler)
 *         .build();
 * }</pre>
 */
@ChannelHandler.Sharable
public class WebSocketInitChannelHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    /**
     * 缺省微任务执行器所建虚拟线程的名称
     */
    private static final String DEFAULT_MICRO_TASK_THREAD_NAME = "turboweb-websocket-handler";

    /**
     * 单条入站消息在聚合后允许的最大字节数，默认10MB
     */
    static final int DEFAULT_MAX_MESSAGE_CONTENT_LENGTH = 10 * 1024 * 1024;

    /**
     * websocket处理的路径表达式
     */
    private final String websocketPath;

    /**
     * 处理websocket的handler
     */
    private final WebSocketChannelHandler webSocketDispatcherHandler;

    /**
     * 单条入站消息在聚合后允许的最大字节数
     */
    private final int maxMessageContentLength;

    private WebSocketInitChannelHandler(Builder builder) {
        this.websocketPath = builder.websocketPath;
        this.webSocketDispatcherHandler = new WebSocketChannelHandler(
                builder.webSocketHandler, builder.microTaskExecutor);
        this.maxMessageContentLength = builder.maxMessageContentLength;
    }

    /**
     * 创建websocket初始化handler构建器，默认使用非受限虚拟线程微任务执行器处理websocket消息
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext channelHandlerContext, FullHttpRequest fullHttpRequest) throws Exception {
        // 再次判断：只有websocket升级协议请求且路径匹配，才由本handler完成协议升级的初始化
        if (isWebSocketUpgrade(fullHttpRequest) && fullHttpRequest.uri().matches(websocketPath)) {
            handleInitWebSocket(channelHandlerContext, fullHttpRequest);
        }
        // 增加引用，防止被当前处理器给释放内存
        fullHttpRequest.retain();
        // 继续向后转发（匹配的握手请求由新追加的协议处理器接收，其余交由后续处理器决定）
        channelHandlerContext.fireChannelRead(fullHttpRequest);
    }

    /**
     * 判断是否为websocket升级协议请求：GET方法，Connection头包含upgrade，且Upgrade头的值为websocket
     *
     * @param request http请求
     */
    private static boolean isWebSocketUpgrade(FullHttpRequest request) {
        if (!HttpMethod.GET.equals(request.method())) {
            return false;
        }
        HttpHeaders headers = request.headers();
        if (!headers.contains(HttpHeaderNames.UPGRADE, "websocket", true)) {
            return false;
        }
        // Connection头可能是逗号分隔的多值（如 keep-alive, Upgrade），做忽略大小写的包含判断
        String connection = headers.get(HttpHeaderNames.CONNECTION);
        return connection != null && connection.toLowerCase().contains("upgrade");
    }

    /**
     * 初始化websocket：改写pipeline。握手请求的uri与请求头无须在此暂存，
     * 握手完成后由协议处理器发出 {@link WebSocketServerProtocolHandler.HandshakeComplete} 事件携带。
     * <p>
     * 追加顺序为协议处理器、帧聚合处理器、分发处理器：入站分片帧先由聚合处理器拼合为完整消息，
     * 分发处理器只接收完整消息帧。协议处理器不丢弃入站pong帧，pong帧交由分发处理器回调业务。
     * </p>
     *
     * @param ctx     管道上下文
     * @param request 握手请求
     */
    private void handleInitWebSocket(ChannelHandlerContext ctx, FullHttpRequest request) {
        ChannelPipeline pipeline = ctx.pipeline();
        String uri = request.uri();
        if (pipeline.get(WebSocketServerProtocolHandler.class) == null) {
            // 入站pong默认由协议处理器丢弃，关闭丢弃后才会流转到分发处理器回调业务
            WebSocketServerProtocolConfig protocolConfig = WebSocketServerProtocolConfig.newBuilder()
                    .websocketPath(uri)
                    .dropPongFrames(false)
                    .build();
            pipeline.addLast(new WebSocketServerProtocolHandler(protocolConfig) {
                @Override
                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                    if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete handshakeComplete) {
                        // 握手完成即移交长生命周期协议：落空闲豁免标记，服务器层空闲管理不再回收
                        ctx.channel().attr(ChannelAttributeKeys.IDLE_EXEMPT).set(Boolean.TRUE);
                        webSocketDispatcherHandler.noticeFinishShakeHand(ctx, handshakeComplete);
                    }
                    super.userEventTriggered(ctx, evt);
                }
            });
            pipeline.addLast(new WebSocketFrameAggregator(maxMessageContentLength) {
                @Override
                protected void handleOversizedMessage(ChannelHandlerContext ctx, WebSocketFrame oversized) {
                    // 单条消息超限后剩余分片无法可靠归类，回关闭帧并断开连接
                    ctx.writeAndFlush(new CloseWebSocketFrame(WebSocketCloseStatus.MESSAGE_TOO_BIG))
                            .addListener(ChannelFutureListener.CLOSE);
                }
            });
            pipeline.addLast(webSocketDispatcherHandler);
        }
    }

    /**
     * {@link WebSocketInitChannelHandler} 的建造者，链式方法校验非法参数立即抛出 {@link IllegalArgumentException}。
     */
    public static final class Builder {

        private String websocketPath;

        private WebSocketHandler webSocketHandler;

        /**
         * 消息处理微任务执行器，null表示未配置（构建时缺省创建非受限虚拟线程微任务执行器）
         */
        private MicroTaskExecutor microTaskExecutor = null;

        /**
         * 单条入站消息在聚合后允许的最大字节数
         */
        private int maxMessageContentLength = DEFAULT_MAX_MESSAGE_CONTENT_LENGTH;

        private Builder() {
        }

        /**
         * 设置websocket处理的路径表达式
         *
         * @param websocketPath 路径表达式，不能为空
         */
        public Builder websocketPath(String websocketPath) {
            if (websocketPath == null || websocketPath.isBlank()) {
                throw new IllegalArgumentException("websocketPath can not be blank");
            }
            this.websocketPath = websocketPath;
            return this;
        }

        /**
         * 设置websocket处理器
         *
         * @param webSocketHandler websocket处理器，不能为null
         */
        public Builder webSocketHandler(WebSocketHandler webSocketHandler) {
            this.webSocketHandler = Objects.requireNonNull(webSocketHandler, "webSocketHandler can not be null");
            return this;
        }

        /**
         * 设置消息处理微任务执行器，websocket消息经其提交执行；执行器的生命周期由传入方管理
         *
         * @param microTaskExecutor 微任务执行器，不能为null
         */
        public Builder microTaskExecutor(MicroTaskExecutor microTaskExecutor) {
            this.microTaskExecutor = Objects.requireNonNull(microTaskExecutor, "microTaskExecutor must not be null");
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
         * 构建websocket初始化handler，未注入微任务执行器时缺省创建非受限虚拟线程微任务执行器
         */
        public WebSocketInitChannelHandler build() {
            if (websocketPath == null || websocketPath.isBlank()) {
                throw new IllegalArgumentException("websocketPath can not be blank");
            }
            Objects.requireNonNull(webSocketHandler, "webSocketHandler can not be null");
            if (microTaskExecutor == null) {
                microTaskExecutor = VirtualThreadMicroTaskExecutor.ofUnlimited(DEFAULT_MICRO_TASK_THREAD_NAME);
            }
            return new WebSocketInitChannelHandler(this);
        }
    }
}
