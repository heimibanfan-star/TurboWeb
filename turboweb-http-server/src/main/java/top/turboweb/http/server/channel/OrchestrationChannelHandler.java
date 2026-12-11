package top.turboweb.http.server.channel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.ReferenceCountUtil;
import top.turboweb.http.connection.SequencedHttpConnection;
import top.turboweb.http.connection.SequencedRequest;
import top.turboweb.http.orchestrator.RequestOrchestrator;
import top.turboweb.http.server.inbound.StreamInBoundHttpData;

import java.util.Objects;

/**
 * http请求编排接入处理器（纯http版本，不可变）。
 * <p>
 * 只接收上游定序处理器封章的 {@link SequencedRequest}：以封装携带的序列号建立
 * 一请求一连接（连接写出的每条消息以该序列号封章，供响应定序），请求载体异步聚合
 * 为整块请求后交给 {@link RequestOrchestrator} 编排执行。
 * 未封章的裸请求（如升级协议握手）不经本处理器，自动透传由后续处理器决定。
 * 本处理器标注了 {@link ChannelHandler.Sharable}，无连接级状态，作为单例由
 * {@link top.turboweb.http.server.HttpApplication} 装配并跨channel复用。
 *
 * <pre>{@code
 * OrchestrationChannelHandler orchestrationHandler = OrchestrationChannelHandler.builder()
 *         .orchestrator(requestOrchestrator)
 *         .build();
 * }</pre>
 */
@ChannelHandler.Sharable
public class OrchestrationChannelHandler extends SimpleChannelInboundHandler<SequencedRequest> {

    /**
     * 请求编排器
     */
    private final RequestOrchestrator requestOrchestrator;

    private OrchestrationChannelHandler(Builder builder) {
        this.requestOrchestrator = builder.requestOrchestrator;
    }

    /**
     * 创建处理器构建器，默认不聚合websocket处理器
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, SequencedRequest sequencedRequest) throws Exception {
        StreamInBoundHttpData carrier = sequencedRequest.request();
        HttpRequest head = carrier.request();
        // 以封装携带的序列号建立一请求一连接
        SequencedHttpConnection connectSession = new SequencedHttpConnection(ctx.channel(), sequencedRequest.sequence());
        // 过渡方案：聚合请求体分块为整块请求再交编排器，流式交付由编排器改造承接。
        // 分块为借用语义，收集期自行 retain，聚合出的整块请求持有这些引用；
        // 请求体提前终止时已收集的分块被收集器丢弃，丢弃回调归还这些引用
        // （丢弃回调只作用于其上游算子，须挂在收集之后）
        carrier.receiveBody()
                .map(ByteBuf::retain)
                .collectList()
                .doOnDiscard(ByteBuf.class, ByteBuf::release)
                .subscribe(chunks -> {
                    FullHttpRequest fullRequest = null;
                    try {
                        ByteBuf content = chunks.isEmpty()
                                ? Unpooled.EMPTY_BUFFER
                                : Unpooled.wrappedBuffer(chunks.toArray(new ByteBuf[0]));
                        fullRequest = new DefaultFullHttpRequest(
                                head.protocolVersion(), head.method(), head.uri(), content);
                        fullRequest.headers().set(head.headers());
                        // 请求引用由编排器在提交前自行持有，本处理器归还聚合出的整块请求引用
                        requestOrchestrator.orchestrate(fullRequest, connectSession);
                    } finally {
                        if (fullRequest != null) {
                            fullRequest.release();
                        }
                        ReferenceCountUtil.release(head);
                    }
                }, error -> ReferenceCountUtil.release(head));
    }

    /**
     * {@link OrchestrationChannelHandler} 的建造者，链式方法校验参数为null立即抛出 {@link NullPointerException}。
     */
    public static final class Builder {

        private RequestOrchestrator requestOrchestrator;

        private Builder() {
        }

        /**
         * 设置请求编排器
         *
         * @param requestOrchestrator 请求编排器，不能为null
         */
        public Builder orchestrator(RequestOrchestrator requestOrchestrator) {
            this.requestOrchestrator = Objects.requireNonNull(requestOrchestrator, "requestOrchestrator can not be null");
            return this;
        }

        /**
         * 构建处理器对象，只处理http请求，默认没有websocket
         */
        public OrchestrationChannelHandler build() {
            Objects.requireNonNull(requestOrchestrator, "requestOrchestrator can not be null");
            return new OrchestrationChannelHandler(this);
        }
    }
}
