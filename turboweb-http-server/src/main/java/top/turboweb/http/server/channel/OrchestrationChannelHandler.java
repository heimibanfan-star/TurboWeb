package top.turboweb.http.server.channel;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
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
 * 一请求一连接（连接写出的每条消息以该序列号封章，供响应定序），请求载体直接交给
 * {@link RequestOrchestrator} 编排执行，请求体以分块热流经编排器订阅喂入解析器。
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
        // 以封装携带的序列号建立一请求一连接
        SequencedHttpConnection connectSession = new SequencedHttpConnection(ctx.channel(), sequencedRequest.sequence());
        try {
            // 编排器在提交前自行持有请求头引用，请求体流的终止由其收尾兜底
            requestOrchestrator.orchestrate(carrier, connectSession);
        } finally {
            // 本处理器是载体的最终消费方：归还随载体转移的请求头引用
            ReferenceCountUtil.release(carrier.request());
        }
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
