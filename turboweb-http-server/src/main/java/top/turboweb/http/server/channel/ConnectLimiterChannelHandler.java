package top.turboweb.http.server.channel;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.AttributeKey;

import java.util.concurrent.Semaphore;

/**
 * 连接限流器。
 * <p>
 * 服务器级单例处理器，标注了 {@link ChannelHandler.Sharable}，同一实例可跨channel复用，
 * 由 {@link top.turboweb.http.server.BootStrapWebServer} 启动时创建，经
 * {@link top.turboweb.http.server.channel.ServerChannelInitializer} 装配到每条管道首位。
 * <p>
 * 限流以信号量许可计量：连接激活时非阻塞占用一个许可，占用成功才向后续处理器传播激活事件；
 * 占不到许可的连接立即关闭，且不向后续处理器传播任何生命周期事件。许可只由真正占用成功的
 * 连接在失活时归还，占用标记随连接存续，重复的失活事件不会重复归还。
 */
@ChannelHandler.Sharable
public class ConnectLimiterChannelHandler extends ChannelInboundHandlerAdapter {

    /**
     * 连接是否占用到许可的标记，随连接存续；失活时取出并清除，保证一次占用只归还一次
     */
    private static final AttributeKey<Boolean> PERMIT_ACQUIRED =
            AttributeKey.valueOf("turboweb.connectLimiter.permitAcquired");

    /**
     * 连接许可，许可数即最大并发连接数；非公平模式，避免排队开销
     */
    private final Semaphore permits;

    /**
     * 以最大并发连接数构造限流器
     *
     * @param maxConnect 最大并发连接数，必须大于0
     */
    public ConnectLimiterChannelHandler(int maxConnect) {
        if (maxConnect <= 0) {
            throw new IllegalArgumentException("maxConnect must be greater than 0");
        }
        this.permits = new Semaphore(maxConnect, false);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        if (!permits.tryAcquire()) {
            ctx.close();
            return;
        }
        ctx.channel().attr(PERMIT_ACQUIRED).set(Boolean.TRUE);
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (Boolean.TRUE.equals(ctx.channel().attr(PERMIT_ACQUIRED).getAndSet(null))) {
            permits.release();
            super.channelInactive(ctx);
        }
    }
}
