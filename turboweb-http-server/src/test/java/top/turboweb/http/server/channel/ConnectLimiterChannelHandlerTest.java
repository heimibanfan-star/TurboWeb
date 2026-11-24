package top.turboweb.http.server.channel;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConnectLimiterChannelHandler} 的连接限流行为锚：
 * 接纳数严格以 maxConnect 为上限，超限连接立即关闭且不向后续处理器传播生命周期事件；
 * 名额获取与归还严格成对——只有真正占到名额的连接失活时才归还，反复拒绝、重复失活都不会改变余量。
 * <p>每条连接以 EmbeddedChannel 模拟，构造即触发 channelActive；数条连接共享同一限流器实例，
 * 以覆盖跨连接共享的计数状态。</p>
 */
class ConnectLimiterChannelHandlerTest {

    /** 以最大并发连接数构造限流器 */
    private static ConnectLimiterChannelHandler limiter(int maxConnect) {
        return new ConnectLimiterChannelHandler(maxConnect);
    }

    /** 记录生命周期事件的后续处理器，置于限流器之后模拟管道下游 */
    private static final class LifecycleRecorder extends ChannelInboundHandlerAdapter {

        private final List<String> events = new ArrayList<>();

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            events.add("active");
            super.channelActive(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            events.add("inactive");
            super.channelInactive(ctx);
        }
    }

    @Test
    @DisplayName("超限连接被关闭，且不向下游传播生命周期事件")
    void rejectedConnectionIsClosedWithoutPropagatingEvents() {
        ConnectLimiterChannelHandler limiter = limiter(1);
        LifecycleRecorder firstRecorder = new LifecycleRecorder();
        EmbeddedChannel first = new EmbeddedChannel(limiter, firstRecorder);
        LifecycleRecorder secondRecorder = new LifecycleRecorder();
        EmbeddedChannel second = new EmbeddedChannel(limiter, secondRecorder);
        try {
            assertTrue(first.isOpen(), "上限内连接必须保持打开");
            assertEquals(List.of("active"), firstRecorder.events, "上限内连接必须向下游传播激活事件");
            assertFalse(second.isOpen(), "超限连接必须被关闭");
            assertEquals(List.of(), secondRecorder.events, "超限连接不得向下游传播任何生命周期事件");
        } finally {
            second.close();
            first.close();
        }
    }

    @Test
    @DisplayName("上限内连接向下游传播激活与失活事件")
    void acceptedConnectionPropagatesLifecycle() {
        ConnectLimiterChannelHandler limiter = limiter(1);
        LifecycleRecorder recorder = new LifecycleRecorder();
        EmbeddedChannel channel = new EmbeddedChannel(limiter, recorder);
        try {
            assertTrue(channel.isOpen());
            assertEquals(List.of("active"), recorder.events, "接纳的连接必须向下游传播激活事件");
            channel.close();
            assertEquals(List.of("active", "inactive"), recorder.events, "关闭后必须向下游传播失活事件");
        } finally {
            channel.close();
        }
    }

    @Test
    @DisplayName("RD-03 回归：反复拒绝关闭不得抬高实际上限")
    void repeatedRejectionsDoNotRaiseEffectiveLimit() {
        ConnectLimiterChannelHandler limiter = limiter(2);
        List<EmbeddedChannel> accepted = new ArrayList<>();
        accepted.add(new EmbeddedChannel(limiter));
        accepted.add(new EmbeddedChannel(limiter));
        try {
            for (int i = 1; i <= 200; i++) {
                EmbeddedChannel rejected = new EmbeddedChannel(limiter);
                assertFalse(rejected.isOpen(), "第 " + i + " 条超限连接必须被拒绝");
            }
            EmbeddedChannel stillRejected = new EmbeddedChannel(limiter);
            assertFalse(stillRejected.isOpen(), "拒绝关闭循环不得释放名额");
        } finally {
            accepted.forEach(EmbeddedChannel::close);
        }
    }

    @Test
    @DisplayName("接纳连接关闭后名额归还")
    void closingAcceptedConnectionReleasesSlot() {
        ConnectLimiterChannelHandler limiter = limiter(1);
        EmbeddedChannel first = new EmbeddedChannel(limiter);
        assertTrue(first.isOpen());
        first.close();
        EmbeddedChannel second = new EmbeddedChannel(limiter);
        try {
            assertTrue(second.isOpen(), "前一条连接关闭后必须能重新接纳");
        } finally {
            second.close();
        }
    }

    @Test
    @DisplayName("重复失活事件只归还一次名额")
    void repeatedInactiveReleasesOnlyOnce() {
        ConnectLimiterChannelHandler limiter = limiter(1);
        EmbeddedChannel first = new EmbeddedChannel(limiter);
        first.pipeline().fireChannelInactive();
        first.pipeline().fireChannelInactive();
        first.close();
        EmbeddedChannel second = new EmbeddedChannel(limiter);
        EmbeddedChannel third = new EmbeddedChannel(limiter);
        try {
            assertTrue(second.isOpen(), "关闭后必须能重新接纳一条");
            assertFalse(third.isOpen(), "重复失活不得多余归还名额");
        } finally {
            second.close();
            third.close();
        }
    }

    @Test
    @DisplayName("并发建连接纳数恰好等于上限，关闭后名额完整归还")
    void concurrentConnectionsNeverExceedLimit() throws Exception {
        int maxConnect = 8;
        int threads = 16;
        int attemptsPerThread = 20;
        ConnectLimiterChannelHandler limiter = limiter(maxConnect);
        List<EmbeddedChannel> opened = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < attemptsPerThread; i++) {
                        EmbeddedChannel channel = new EmbeddedChannel(limiter);
                        if (channel.isOpen()) {
                            opened.add(channel);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "connect-limiter-worker-" + t);
            worker.start();
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "并发建连用例必须在超时前完成");
        assertEquals(maxConnect, opened.size(), "并发建连接纳数必须恰好等于上限");
        opened.forEach(EmbeddedChannel::close);
        EmbeddedChannel next = new EmbeddedChannel(limiter);
        try {
            assertTrue(next.isOpen(), "全部连接关闭后名额必须完整归还");
        } finally {
            next.close();
        }
    }

    @Test
    @DisplayName("上限非正时构造立即失败")
    void constructorRejectsNonPositiveLimit() {
        assertThrows(IllegalArgumentException.class, () -> limiter(0));
        assertThrows(IllegalArgumentException.class, () -> limiter(-1));
    }
}