package top.turboweb.websocket;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.AttributeKey;
import top.turboweb.concurrent.thread.MicroTaskExecutor;

import java.util.Objects;

/**
 * 处理websocket的handler，入站帧经会话级串行队列交给注入的微任务执行器异步执行。
 * <p>
 * 同一会话的帧按到达顺序逐个执行，同一时刻至多一个帧的处理在途；不同会话之间互不阻塞。
 * 连接关闭回调排在已提交的消息之后执行，不与在途消息并发；串行队列或执行器不再受理时，
 * 关闭回调改在提交线程直接执行，不丢弃。
 * </p>
 * <p>
 * 构造期传入 {@link MicroTaskExecutor}：入站帧在提交前自持引用，任务执行完毕与任务未执行
 * 两种收尾分别由任务体与拒绝回调归还该引用；任务未执行（执行器拒绝受理）即丢弃该帧。
 * 执行器的选型（非受限虚拟线程或工作窃取）与其生命周期回收
 * 归装配方管理，本handler不建线程池也不关闭执行器。
 * </p>
 */
@ChannelHandler.Sharable
public class WebSocketChannelHandler extends SimpleChannelInboundHandler<WebSocketFrame> {

    /**
     * 会话挂载在channel附件上的键：一个channel对应一个会话，握手完成时挂载，随channel自然回收
     */
    private static final AttributeKey<WebSocketSession> SESSION_KEY = AttributeKey.valueOf("top.turboweb.websocket.session");
    /**
     * 会话级串行队列挂载在channel附件上的键：一个channel对应一个队列，随channel自然回收
     */
    private static final AttributeKey<SerialQueue> QUEUE_KEY = AttributeKey.valueOf("top.turboweb.websocket.serialQueue");
    private final WebSocketHandler webSocketHandler;
    /**
     * 消息处理微任务执行器：由装配方创建并注入，入站帧的处理任务经其submit执行
     */
    private final MicroTaskExecutor microTaskExecutor;

    public WebSocketChannelHandler(WebSocketHandler webSocketHandler, MicroTaskExecutor microTaskExecutor) {
        this.webSocketHandler = webSocketHandler;
        this.microTaskExecutor = Objects.requireNonNull(microTaskExecutor, "microTaskExecutor must not be null");
    }

    @Override
    protected void channelRead0(ChannelHandlerContext channelHandlerContext, WebSocketFrame webSocketFrame) throws Exception {
        WebSocketSession webSocketSession = getWebSocketSession(channelHandlerContext);
        SerialQueue serialQueue = getSerialQueue(channelHandlerContext);
        // 使用前自持引用，防止被当前处理器给释放内存；任务执行完毕与拒绝受理两路收尾统一归还
        webSocketFrame.retain();
        serialQueue.execute(
                () -> {
                    try {
                        dispatch(webSocketSession, webSocketFrame);
                    } finally {
                        webSocketFrame.release();
                    }
                },
                webSocketFrame::release);
    }

    /**
     * 按帧的具体类型分派到对应的裸帧回调，文本、二进制、ping、pong 之外的帧不做处理。
     *
     * @param session        websocket会话
     * @param webSocketFrame 入站帧
     */
    private void dispatch(WebSocketSession session, WebSocketFrame webSocketFrame) {
        if (webSocketFrame instanceof TextWebSocketFrame textWebSocketFrame) {
            webSocketHandler.onUnSafeText(session, textWebSocketFrame);
        } else if (webSocketFrame instanceof BinaryWebSocketFrame binaryWebSocketFrame) {
            webSocketHandler.onUnSafeBinary(session, binaryWebSocketFrame);
        } else if (webSocketFrame instanceof PingWebSocketFrame pingWebSocketFrame) {
            webSocketHandler.onUnSafePing(session, pingWebSocketFrame);
        } else if (webSocketFrame instanceof PongWebSocketFrame pongWebSocketFrame) {
            webSocketHandler.onUnSafePong(session, pongWebSocketFrame);
        }
    }

    /**
     * 获取websocket的session
     *
     * @param ctx 管道上下文
     */
    private WebSocketSession getWebSocketSession(ChannelHandlerContext ctx) {
        // 获取挂载在channel附件上的session
        WebSocketSession webSocketSession = ctx.channel().attr(SESSION_KEY).get();
        if (webSocketSession == null) {
            // 关闭管道
            ctx.channel().close();
            // 会话尚未建立
            throw new WebSocketException("websocket session does not exist");
        }
        return webSocketSession;
    }

    /**
     * 获取会话的串行队列，不存在时创建并挂载到channel附件上。
     *
     * @param ctx 管道上下文
     */
    private SerialQueue getSerialQueue(ChannelHandlerContext ctx) {
        Channel channel = ctx.channel();
        SerialQueue serialQueue = channel.attr(QUEUE_KEY).get();
        if (serialQueue != null) {
            return serialQueue;
        }
        SerialQueue created = new SerialQueue(microTaskExecutor);
        serialQueue = channel.attr(QUEUE_KEY).setIfAbsent(created);
        return serialQueue == null ? created : serialQueue;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        try {
            // 摘除挂载在channel附件上的session与串行队列（仅为避免后续误读，附件本身随channel回收）
            WebSocketSession webSocketSession = ctx.channel().attr(SESSION_KEY).getAndSet(null);
            SerialQueue serialQueue = ctx.channel().attr(QUEUE_KEY).getAndSet(null);
            if (serialQueue == null) {
                // 握手完成前即断开：无队列可排队，直接回调
                webSocketHandler.onClose(webSocketSession);
            } else {
                // 关闭回调排在已提交的消息之后，保证不与在途消息并发；队列或执行器不再受理时
                // 改在提交线程直接执行，关闭回调不丢弃。任务体与拒绝分支互斥，每次提交只执行其一
                Runnable closeCallback = () -> webSocketHandler.onClose(webSocketSession);
                serialQueue.execute(closeCallback, closeCallback);
                serialQueue.close();
            }
        } finally {
            ctx.fireChannelInactive();
        }
    }

    /**
     * 通知websocket握手完成
     *
     * @param ctx               管道上下文
     * @param handshakeComplete 握手完成事件，携带握手请求的uri与请求头
     */
    public void noticeFinishShakeHand(ChannelHandlerContext ctx, WebSocketServerProtocolHandler.HandshakeComplete handshakeComplete) {
        // 以握手请求的uri与请求头创建websocket的会话，挂载到channel附件上
        WebSocketSession webSocketSession = new StandardWebSocketSession(
                ctx.channel(), handshakeComplete.requestUri(), handshakeComplete.requestHeaders());
        ctx.channel().attr(SESSION_KEY).set(webSocketSession);
        // 调用open方法
        webSocketHandler.onOpen(webSocketSession);
    }
}
