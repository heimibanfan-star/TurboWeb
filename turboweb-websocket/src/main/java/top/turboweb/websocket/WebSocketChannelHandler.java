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
 * 处理websocket的handler，入站帧经会话级调度器交给注入的微任务执行器异步执行。
 * <p>
 * 同一会话的帧按到达顺序逐个执行，同一时刻至多一个帧的处理在途；不同会话之间互不阻塞。
 * 调度器在握手完成时与会话一并创建并挂载到channel附件，连接关闭时关闭并摘除；关闭丢弃
 * 尚未开始处理的挂起帧，已交给执行器的在途帧照常执行完毕，关闭回调不与在途消息做顺序编排。
 * </p>
 * <p>
 * 构造期传入 {@link MicroTaskExecutor}：入站帧经调度器自持引用，任务执行完毕与任务未受理
 * 两种收尾分别由任务体与收尾回调归还该引用；任务未受理（执行器拒绝受理）即丢弃该帧。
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
     * 会话级调度器挂载在channel附件上的键：一个channel对应一个调度器，握手完成时与会话一并挂载
     */
    private static final AttributeKey<SessionWorkScheduler> SCHEDULER_KEY =
            AttributeKey.valueOf("top.turboweb.websocket.sessionWorkScheduler");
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
        // 调度器与会话在握手完成时一并挂载，入站帧到达时必已存在
        SessionWorkScheduler scheduler = channelHandlerContext.channel().attr(SCHEDULER_KEY).get();
        if (scheduler == null) {
            // 握手尚未完成：关闭管道并拒绝处理
            channelHandlerContext.channel().close();
            throw new WebSocketException("websocket session does not exist");
        }
        scheduler.schedule(webSocketFrame);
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

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        try {
            // 摘除挂载在channel附件上的session与调度器（仅为避免后续误读，附件本身随channel回收）
            WebSocketSession webSocketSession = ctx.channel().attr(SESSION_KEY).getAndSet(null);
            SessionWorkScheduler scheduler = ctx.channel().attr(SCHEDULER_KEY).getAndSet(null);
            if (scheduler != null) {
                // 丢弃尚未开始处理的挂起帧并归还引用；在途帧由执行器执行完毕，本方法不等待
                scheduler.close();
            }
            if (webSocketSession != null) {
                // 握手完成前即断开的连接没有会话，不回调关闭，与open保持成对
                webSocketHandler.onClose(webSocketSession);
            }
        } finally {
            ctx.fireChannelInactive();
        }
    }

    /**
     * 通知websocket握手完成：创建会话与会话级调度器并挂载到channel附件，随后回调open。
     *
     * @param ctx               管道上下文
     * @param handshakeComplete 握手完成事件，携带握手请求的uri与请求头
     */
    public void noticeFinishShakeHand(ChannelHandlerContext ctx, WebSocketServerProtocolHandler.HandshakeComplete handshakeComplete) {
        // 以握手请求的uri与请求头创建websocket的会话，调度器与之一并挂载到channel附件上
        Channel channel = ctx.channel();
        WebSocketSession webSocketSession = new StandardWebSocketSession(
                channel, handshakeComplete.requestUri(), handshakeComplete.requestHeaders());
        SessionWorkScheduler scheduler = new SessionWorkScheduler(microTaskExecutor,
                frame -> dispatch(webSocketSession, frame));
        channel.attr(SESSION_KEY).set(webSocketSession);
        channel.attr(SCHEDULER_KEY).set(scheduler);
        // 调用open方法
        webSocketHandler.onOpen(webSocketSession);
    }
}
