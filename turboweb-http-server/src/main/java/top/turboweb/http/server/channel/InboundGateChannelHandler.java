package top.turboweb.http.server.channel;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import top.turboweb.http.server.inbound.GateInboundHttpData;
import top.turboweb.http.server.inbound.StreamInBoundHttpData;

/**
 * 入站门处理器：替代请求体聚合器，把入站 HTTP 对象门控为流式请求载体。
 * <p>
 * 请求头到达即产生 {@link StreamInBoundHttpData} 载体向下游派发一次，
 * 其后的请求体分块 retain 入队喂入载体的请求体热流，不再向下游派发；请求体收齐时结束热流。
 * 头消息自身即终止块时（http2 首部帧带 END_STREAM，流编解码产出整块请求），
 * 其请求体随头一并入队并立即收齐，整块消息的引用随载体转移给下游，本处理器不再释放。
 * 下游订阅者消费分块的速度经读信号反馈到本处理器，按字节水位裁决是否继续从通道读取，
 * 形成入站背压：队列达到高水位即停读，消费回落后再恢复读取。
 * </p>
 * <p>
 * 读控制作用在本处理器所挂的通道上：http/1.1 管道中为连接通道，http2 子流管道中为子流通道，
 * 协议差异由管道装配位置决定，本处理器不感知协议。请求头到达时关闭自动读、改为按水位手动读取，
 * 请求体收齐时恢复自动读以承接下一请求头；握手与协议协商阶段保持自动读不受影响。
 * 请求体被提前终止（订阅取消或异常终止）时经载体的终止信号同样恢复自动读，
 * 残余请求体分块逐个丢弃直至收齐，连接保活承接下一请求。
 * </p>
 * <p>
 * 本处理器持有连接级读控状态与当前请求体状态，须每条连接（或每条子流）新建，不可跨通道复用。
 * 全部读控状态仅在 eventLoop 线程访问；消费方的读信号经 eventLoop 调度后裁决。
 * </p>
 */
public class InboundGateChannelHandler extends ChannelInboundHandlerAdapter {

    /** 请求体队列字节高水位：达到即停读 */
    private final int highWatermark;

    /** 当前正在收体的请求载体；请求体收齐后置空 */
    private GateInboundHttpData current;

    /** 是否已发出读取且尚未收到读取完成回调，串行化读取避免读风暴 */
    private boolean readPending;

    /** 是否有请求体正在流式读取（自动读已关闭） */
    private boolean streaming;

    /** 请求体提前终止后是否正在丢弃残余分块，直至请求体收齐 */
    private boolean discarding;

    /** 连接是否已失活 */
    private boolean closed;

    /**
     * 构建入站门处理器。
     *
     * @param highWatermark 请求体队列字节高水位，须为正数
     */
    public InboundGateChannelHandler(int highWatermark) {
        if (highWatermark < 1) {
            throw new IllegalArgumentException("highWatermark must be greater than 0");
        }
        this.highWatermark = highWatermark;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof HttpRequest head) {
            // 升级协议握手等非普通请求不经门控，原样透传
            if (head.headers().contains(HttpHeaderNames.UPGRADE)) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (closed) {
                ReferenceCountUtil.release(head);
                return;
            }
            GateInboundHttpData carrier = new GateInboundHttpData(head, () -> signalRead(ctx), () -> signalTermination(ctx));
            current = carrier;
            discarding = false;
            streaming = true;
            ctx.channel().config().setAutoRead(false);
            if (msg instanceof HttpContent content) {
                // 头消息自带请求体（http2 首部帧带 END_STREAM 时流编解码产出整块请求）：
                // 先取分块并收齐再派发载体，派发后整块消息的引用归下游，本处理器不得再触碰
                ByteBuf buf = content.content();
                if (buf.isReadable()) {
                    buf.retain();
                    carrier.enqueue(buf);
                }
                carrier.complete();
                ctx.fireChannelRead(carrier);
                current = null;
                streaming = false;
                ctx.channel().config().setAutoRead(true);
            } else {
                ctx.fireChannelRead(carrier);
                tryRead(ctx);
            }
            return;
        }
        if (msg instanceof HttpContent content) {
            if (current == null) {
                if (discarding) {
                    // 请求体已提前终止：丢弃残余分块直至收齐，连接保活
                    if (content instanceof LastHttpContent) {
                        discarding = false;
                    }
                    ReferenceCountUtil.release(content);
                    return;
                }
                // 无在收请求体（升级协议或残余流入）：原样透传
                ctx.fireChannelRead(msg);
                return;
            }
            // 交付期间下游可能提前终止载体并清空在收状态，本段一律使用局部引用
            GateInboundHttpData carrier = current;
            ByteBuf buf = content.content();
            if (buf.isReadable()) {
                buf.retain();
                carrier.enqueue(buf);
            }
            if (content instanceof LastHttpContent) {
                carrier.complete();
                current = null;
                streaming = false;
                ctx.channel().config().setAutoRead(true);
            }
            ReferenceCountUtil.release(content);
            return;
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        readPending = false;
        tryRead(ctx);
        ctx.fireChannelReadComplete();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        closed = true;
        streaming = false;
        if (current != null) {
            current.abort(new IllegalStateException("connection is closed"));
            current = null;
        }
        ctx.fireChannelInactive();
    }

    /**
     * 消费方读信号：把水位裁决调度回 eventLoop 线程执行。
     * 分块消费可能发生在订阅者线程，读控状态不可跨线程裸改。
     */
    private void signalRead(ChannelHandlerContext ctx) {
        if (ctx.executor().inEventLoop()) {
            tryRead(ctx);
        } else {
            ctx.executor().execute(() -> tryRead(ctx));
        }
    }

    /**
     * 载体终止信号：把恢复读控调度回 eventLoop 线程执行。
     * 取消可能发生在订阅者线程，读控状态不可跨线程裸改。
     */
    private void signalTermination(ChannelHandlerContext ctx) {
        if (ctx.executor().inEventLoop()) {
            terminateBody(ctx);
        } else {
            ctx.executor().execute(() -> terminateBody(ctx));
        }
    }

    /**
     * 请求体提前终止后的读控恢复：仅在 eventLoop 线程执行。
     * 当前载体确已终止时清空在收状态、恢复自动读，残余分块转入丢弃直至收齐，连接保活。
     * 终止信号晚于请求体收齐或下一请求头到达时为空操作。
     */
    private void terminateBody(ChannelHandlerContext ctx) {
        if (closed || current == null || !current.isTerminated()) {
            return;
        }
        current = null;
        streaming = false;
        discarding = true;
        ctx.channel().config().setAutoRead(true);
    }

    /**
     * 按水位裁决是否继续读取：仅在 eventLoop 线程执行。
     * 未在流式读取、已有读取在途、连接已失活或队列达到高水位时不再读取。
     */
    private void tryRead(ChannelHandlerContext ctx) {
        if (!streaming || readPending || closed) {
            return;
        }
        if (current != null && current.queuedBytes() >= highWatermark) {
            return;
        }
        readPending = true;
        ctx.read();
    }
}