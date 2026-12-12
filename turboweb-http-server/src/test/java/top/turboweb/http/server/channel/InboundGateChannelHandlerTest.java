package top.turboweb.http.server.channel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import io.netty.util.concurrent.EventExecutor;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import top.turboweb.http.server.inbound.GateInboundHttpData;
import top.turboweb.http.server.inbound.StreamInBoundHttpData;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 入站门处理器用例：载体产生、请求体热流交付、引用计数释放与自动读开关。
 */
class InboundGateChannelHandlerTest {

    private static HttpRequest post(String uri) {
        return new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, uri);
    }

    private static ByteBuf buf(String text) {
        return Unpooled.buffer().writeBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void headProducesCarrierAndDisablesAutoRead() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        HttpRequest head = post("/upload");
        ch.writeInbound(head);

        StreamInBoundHttpData carrier = ch.readInbound();
        assertNotNull(carrier);
        assertSame(head, carrier.request());
        assertFalse(ch.config().isAutoRead());
        ch.finish();
    }

    @Test
    void bodyDeliveredThroughFluxAndReleasedOnConsume() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf data = buf("hello");
        ch.writeInbound(new DefaultHttpContent(data));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertTrue(ch.config().isAutoRead());

        List<byte[]> chunks = carrier.receiveBody()
                .map(b -> {
                    byte[] arr = new byte[b.readableBytes()];
                    b.readBytes(arr);
                    return arr;
                })
                .collectList()
                .block();

        assertNotNull(chunks);
        assertEquals(1, chunks.size());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), chunks.getFirst());
        assertEquals(0, data.refCnt());
        ch.finish();
    }

    @Test
    void retainedChunkSurvivesAfterOnNext() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf data = buf("keep");
        ch.writeInbound(new DefaultHttpContent(data));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

        List<ByteBuf> retained = carrier.receiveBody()
                .map(ByteBuf::retain)
                .collectList()
                .block();

        assertNotNull(retained);
        assertEquals(1, retained.size());
        // 流已在 onNext 返回后释放自身引用，订阅者 retain 的引用仍在
        assertEquals(1, data.refCnt());
        retained.forEach(ByteBuf::release);
        assertEquals(0, data.refCnt());
        ch.finish();
    }

    @Test
    void chunkReleasedAfterOnNextWithoutRetain() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf data = buf("borrow");
        ch.writeInbound(new DefaultHttpContent(data));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

        List<ByteBuf> stashed = carrier.receiveBody()
                .collectList()
                .block();

        assertNotNull(stashed);
        assertEquals(1, stashed.size());
        // 未 retain：onNext 返回后流即释放，收集到的引用已失效
        assertEquals(0, data.refCnt());
        ch.finish();
    }

    @Test
    void cancelReleasesQueuedChunks() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf data = buf("pending");
        ch.writeInbound(new DefaultHttpContent(data));

        BaseSubscriber<ByteBuf> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(0);
            }
        };
        carrier.receiveBody().subscribe(subscriber);
        subscriber.cancel();

        assertEquals(0, data.refCnt());
        ch.finish();
    }

    @Test
    void channelInactiveReleasesQueuedChunksWithSubscriber() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf data = buf("pending");
        ch.writeInbound(new DefaultHttpContent(data));

        BaseSubscriber<ByteBuf> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(0);
            }
        };
        carrier.receiveBody().subscribe(subscriber);
        ch.close();

        assertEquals(0, data.refCnt());
    }

    @Test
    void channelInactiveReleasesQueuedChunksWithoutSubscriber() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();
        assertNotNull(carrier);

        ByteBuf data = buf("orphan");
        ch.writeInbound(new DefaultHttpContent(data));
        ch.close();

        assertEquals(0, data.refCnt());
    }

    @Test
    void upgradeRequestPassesThrough() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        HttpRequest upgrade = post("/ws");
        upgrade.headers().set(HttpHeaderNames.UPGRADE, "websocket");
        ch.writeInbound(upgrade);

        Object out = ch.readInbound();
        assertSame(upgrade, out);
        assertTrue(ch.config().isAutoRead());
        ch.finish();
    }

    @Test
    void rejectsNonPositiveWatermark() {
        assertThrows(IllegalArgumentException.class, () -> new InboundGateChannelHandler(0));
        assertThrows(IllegalArgumentException.class, () -> new InboundGateChannelHandler(-1));
    }

    @Test
    void readyChunksCombinedIntoSingleOnNext() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf a = buf("abc");
        ByteBuf b = buf("def");
        ByteBuf c = buf("ghi");
        ch.writeInbound(new DefaultHttpContent(a));
        ch.writeInbound(new DefaultHttpContent(b));
        ch.writeInbound(new DefaultHttpContent(c));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        carrier.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        // 三个就绪分块合并为一个组合分块，只回调一次 onNext
        assertEquals(1, subscriber.chunks.size());
        assertTrue(subscriber.sawComposite);
        assertArrayEquals("abcdefghi".getBytes(StandardCharsets.UTF_8), subscriber.chunks.getFirst());
        assertTrue(subscriber.completed);
        assertEquals(0, a.refCnt());
        assertEquals(0, b.refCnt());
        assertEquals(0, c.refCnt());
        ch.finish();
    }

    @Test
    void retainedCompositeSurvivesAfterOnNext() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf a = buf("keep1");
        ByteBuf b = buf("keep2");
        ch.writeInbound(new DefaultHttpContent(a));
        ch.writeInbound(new DefaultHttpContent(b));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

        RecordingSubscriber subscriber = new RecordingSubscriber(true);
        carrier.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        assertEquals(1, subscriber.retained.size());
        assertTrue(subscriber.sawComposite);
        // 组合分块被订阅者 retain：载体释放自身引用后组件仍存活
        assertEquals(1, a.refCnt());
        assertEquals(1, b.refCnt());
        subscriber.retained.forEach(ByteBuf::release);
        assertEquals(0, a.refCnt());
        assertEquals(0, b.refCnt());
        ch.finish();
    }

    @Test
    void batchCappedAndRemainderDeliveredOnNextDemand() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        List<ByteBuf> datas = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ByteBuf data = buf("x");
            datas.add(data);
            ch.writeInbound(new DefaultHttpContent(data));
        }
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        carrier.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        // 首批至多 16 个组件，余量留在队列
        assertEquals(1, subscriber.chunks.size());
        assertEquals(16, subscriber.chunks.getFirst().length);
        assertFalse(subscriber.completed);

        subscriber.demand(1);
        assertEquals(2, subscriber.chunks.size());
        assertEquals(4, subscriber.chunks.get(1).length);
        assertTrue(subscriber.completed);
        datas.forEach(data -> assertEquals(0, data.refCnt()));
        ch.finish();
    }

    @Test
    void cancelRestoresAutoReadAndDiscardsResidualBody() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        ByteBuf data = buf("pending");
        ch.writeInbound(new DefaultHttpContent(data));

        BaseSubscriber<ByteBuf> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(0);
            }
        };
        carrier.receiveBody().subscribe(subscriber);
        subscriber.cancel();

        // 取消即恢复自动读，连接保活
        assertEquals(0, data.refCnt());
        assertTrue(ch.config().isAutoRead());

        // 残余分块逐个丢弃，不再向下游派发
        ByteBuf residual = buf("residual");
        ch.writeInbound(new DefaultHttpContent(residual));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertEquals(0, residual.refCnt());
        assertNull(ch.readInbound());

        // 下一请求正常门控与交付
        ch.writeInbound(post("/next"));
        StreamInBoundHttpData next = ch.readInbound();
        assertNotNull(next);
        assertFalse(ch.config().isAutoRead());
        ByteBuf nextBody = buf("ok");
        ch.writeInbound(new DefaultHttpContent(nextBody));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertTrue(ch.config().isAutoRead());
        List<byte[]> chunks = next.receiveBody()
                .map(b -> {
                    byte[] arr = new byte[b.readableBytes()];
                    b.readBytes(arr);
                    return arr;
                })
                .collectList()
                .block();
        assertNotNull(chunks);
        assertEquals(1, chunks.size());
        assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), chunks.getFirst());
        assertEquals(0, nextBody.refCnt());
        ch.finish();
    }

    @Test
    void abortRestoresAutoReadAndDiscardsResidualBody() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        GateInboundHttpData carrier = (GateInboundHttpData) ch.readInbound();

        ByteBuf data = buf("pending");
        ch.writeInbound(new DefaultHttpContent(data));

        List<Throwable> errors = new ArrayList<>();
        BaseSubscriber<ByteBuf> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(0);
            }

            @Override
            protected void hookOnError(Throwable throwable) {
                errors.add(throwable);
            }
        };
        carrier.receiveBody().subscribe(subscriber);
        carrier.abort(new IllegalStateException("rejected"));

        // 异常终止：订阅者以异常收场，队列释放，自动读恢复
        assertEquals(1, errors.size());
        assertEquals(0, data.refCnt());
        assertTrue(ch.config().isAutoRead());

        // 残余分块丢弃至收齐，下一请求正常承接
        ByteBuf residual = buf("residual");
        ch.writeInbound(new DefaultHttpContent(residual));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertEquals(0, residual.refCnt());
        assertNull(ch.readInbound());
        ch.writeInbound(post("/next"));
        StreamInBoundHttpData next = ch.readInbound();
        assertNotNull(next);
        assertFalse(ch.config().isAutoRead());
        ch.writeInbound(new DefaultHttpContent(buf("ok")));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertTrue(ch.config().isAutoRead());
        ch.finish();
    }

    @Test
    void abortAfterBodyCompletedDoesNotDisturbNextRequest() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        GateInboundHttpData carrier = (GateInboundHttpData) ch.readInbound();

        ByteBuf data = buf("late");
        ch.writeInbound(new DefaultHttpContent(data));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertTrue(ch.config().isAutoRead());

        // 收齐后订阅者尚未消费时异常终止：终止信号迟到，当前无在收载体，应为空操作
        carrier.abort(new IllegalStateException("too late"));
        assertEquals(0, data.refCnt());
        assertTrue(ch.config().isAutoRead());

        // 下一请求的自动读开关与请求体交付不受迟到信号影响
        ch.writeInbound(post("/next"));
        StreamInBoundHttpData next = ch.readInbound();
        assertNotNull(next);
        assertFalse(ch.config().isAutoRead());
        ByteBuf nextBody = buf("ok");
        ch.writeInbound(new DefaultHttpContent(nextBody));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertTrue(ch.config().isAutoRead());
        List<byte[]> chunks = next.receiveBody()
                .map(b -> {
                    byte[] arr = new byte[b.readableBytes()];
                    b.readBytes(arr);
                    return arr;
                })
                .collectList()
                .block();
        assertNotNull(chunks);
        assertEquals(1, chunks.size());
        assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), chunks.getFirst());
        ch.finish();
    }

    @Test
    void newHeadClearsDiscardingState() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ch.writeInbound(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();

        BaseSubscriber<ByteBuf> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(0);
            }
        };
        carrier.receiveBody().subscribe(subscriber);
        subscriber.cancel();
        assertTrue(ch.config().isAutoRead());

        // 残余尚未收齐时下一请求头先到达：丢弃状态随新请求头复位
        ch.writeInbound(post("/next"));
        StreamInBoundHttpData next = ch.readInbound();
        assertNotNull(next);
        assertFalse(ch.config().isAutoRead());
        ByteBuf nextBody = buf("ok");
        ch.writeInbound(new DefaultHttpContent(nextBody));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        List<byte[]> chunks = next.receiveBody()
                .map(b -> {
                    byte[] arr = new byte[b.readableBytes()];
                    b.readBytes(arr);
                    return arr;
                })
                .collectList()
                .block();
        assertNotNull(chunks);
        assertEquals(1, chunks.size());
        assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), chunks.getFirst());
        assertEquals(0, nextBody.refCnt());

        // 再下一请求的请求体不被丢弃状态误吞
        ch.writeInbound(post("/third"));
        StreamInBoundHttpData third = ch.readInbound();
        assertNotNull(third);
        ch.writeInbound(new DefaultHttpContent(buf("again")));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        List<byte[]> thirdChunks = third.receiveBody()
                .map(b -> {
                    byte[] arr = new byte[b.readableBytes()];
                    b.readBytes(arr);
                    return arr;
                })
                .collectList()
                .block();
        assertNotNull(thirdChunks);
        assertEquals(1, thirdChunks.size());
        assertArrayEquals("again".getBytes(StandardCharsets.UTF_8), thirdChunks.getFirst());
        ch.finish();
    }

    @Test
    void fullRequestHeadDeliversBodyAndRestoresAutoRead() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        ByteBuf data = buf("hello");
        FullHttpRequest full = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload", data);

        ch.writeInbound(full);

        StreamInBoundHttpData carrier = ch.readInbound();
        assertSame(full, carrier.request(), "整块请求作为头消息到达，载体承载同一对象");
        assertTrue(ch.config().isAutoRead(), "头消息自带终止块，请求体立即收齐");

        List<ByteBuf> retained = carrier.receiveBody().map(ByteBuf::retain).collectList().block();
        assertNotNull(retained);
        assertEquals(1, retained.size());
        assertEquals("hello", retained.getFirst().toString(StandardCharsets.UTF_8));
        retained.forEach(ByteBuf::release);
        // 整块消息的引用随载体转移给下游，本处理器不释放
        assertEquals(1, full.refCnt());
        full.release();
        assertEquals(0, data.refCnt());

        // 在收状态已清空，下一请求照常门控
        ch.writeInbound(post("/next"));
        assertNotNull(ch.readInbound());
        assertFalse(ch.config().isAutoRead());
        ch.finish();
    }

    @Test
    void bodylessFullRequestCompletesBodyImmediately() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024));
        FullHttpRequest full = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/a");

        ch.writeInbound(full);

        StreamInBoundHttpData carrier = ch.readInbound();
        assertTrue(ch.config().isAutoRead(), "无体整块请求立即收齐");
        List<ByteBuf> chunks = carrier.receiveBody().collectList().block();
        assertNotNull(chunks);
        assertTrue(chunks.isEmpty(), "无体请求的请求体流订阅即正常结束");
        assertEquals(1, full.refCnt());
        full.release();
        ch.finish();
    }

    @Test
    void fullRequestHeadRejectedDownstreamKeepsGateConsistent() {
        EmbeddedChannel ch = new EmbeddedChannel(new InboundGateChannelHandler(1024), new SequencerChannelHandler(1));
        ch.writeInbound(post("/1"));
        assertNotNull(ch.readInbound(), "首个请求占满在途窗口");

        ByteBuf data = buf("hello");
        FullHttpRequest full = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/2", data);
        // 整块请求作为头消息到达即被下游拒收：终止信号同步清空在收状态，门不得再触碰该载体
        ch.writeInbound(full);

        assertEquals(0, full.refCnt(), "拒收方释放随载体转移的请求头引用");
        assertEquals(0, data.refCnt(), "头消息自带的请求体分块不泄漏");
        assertTrue(ch.config().isAutoRead(), "拒收后恢复自动读");
        assertFalse(ch.isOpen(), "在途请求数超过阈值断开连接");
    }

    @Test
    void headArrivalIssuesReadBeforeReadComplete() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(1024), probes.afterGate);
        // 只派发请求头、不触发读取完成回调：隔离头到达自身发起的那次读取
        ch.pipeline().fireChannelRead(post("/upload"));

        assertNotNull(ch.readInbound());
        assertFalse(ch.config().isAutoRead());
        assertEquals(1, probes.manualReads(), "头到达即关闭自动读并发起一次手动读取");
        ch.finishAndReleaseAll();
    }

    @Test
    void readCompleteIssuesReadWhenQueueBelowWatermark() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(1024), probes.afterGate);
        ch.pipeline().fireChannelRead(post("/upload"));
        assertNotNull(ch.readInbound());
        assertEquals(1, probes.manualReads());

        ch.pipeline().fireChannelReadComplete();
        assertEquals(2, probes.manualReads(), "读取完成回调复位在途标记后按水位续读");
        ch.finishAndReleaseAll();
    }

    @Test
    void queueReachingWatermarkStopsRead() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(8), probes.afterGate);
        ch.pipeline().fireChannelRead(post("/upload"));
        GateInboundHttpData carrier = (GateInboundHttpData) ch.readInbound();

        ByteBuf data = buf("12345678");
        ch.pipeline().fireChannelRead(new DefaultHttpContent(data));
        ch.pipeline().fireChannelReadComplete();

        assertEquals(8, carrier.queuedBytes());
        assertEquals(1, probes.manualReads(), "队列字节恰好达到高水位即停读，不得续读");
        carrier.abort(new IllegalStateException("test end"));
        assertEquals(0, data.refCnt());
        ch.finishAndReleaseAll();
    }

    @Test
    void queueBelowWatermarkKeepsReading() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(8), probes.afterGate);
        ch.pipeline().fireChannelRead(post("/upload"));
        GateInboundHttpData carrier = (GateInboundHttpData) ch.readInbound();

        ByteBuf data = buf("1234567");
        ch.pipeline().fireChannelRead(new DefaultHttpContent(data));
        ch.pipeline().fireChannelReadComplete();

        assertEquals(7, carrier.queuedBytes());
        assertEquals(2, probes.manualReads(), "队列未达高水位时读取完成回调继续续读");
        carrier.abort(new IllegalStateException("test end"));
        assertEquals(0, data.refCnt());
        ch.finishAndReleaseAll();
    }

    @Test
    void consumptionResumesReadThroughReadSignal() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(8), probes.afterGate);
        ch.pipeline().fireChannelRead(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();
        ByteBuf data = buf("12345678");
        ch.pipeline().fireChannelRead(new DefaultHttpContent(data));
        ch.pipeline().fireChannelReadComplete();
        assertEquals(1, probes.manualReads(), "达到高水位后停读");

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        carrier.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        assertEquals(1, subscriber.chunks.size());
        assertEquals(0, data.refCnt());
        // 读信号在 eventLoop 线程同步裁决：消费回落后立即续读，不经任务队列延迟
        assertEquals(2, probes.manualReads(), "分块消费后队列回落，经读信号恢复读取");
        ch.finishAndReleaseAll();
    }

    @Test
    void pendingReadSuppressesDuplicateReadSignal() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(1024), probes.afterGate);
        ch.pipeline().fireChannelRead(post("/upload"));
        StreamInBoundHttpData carrier = ch.readInbound();
        ch.pipeline().fireChannelRead(new DefaultHttpContent(buf("ab")));
        assertEquals(1, probes.manualReads());

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        carrier.receiveBody().subscribe(subscriber);
        subscriber.demand(1);
        assertEquals(1, subscriber.chunks.size());
        assertEquals(1, probes.manualReads(), "已有读取在途时读信号不得重复发起读取");

        ch.pipeline().fireChannelReadComplete();
        assertEquals(2, probes.manualReads(), "读取完成回调复位在途标记后才续读");
        ch.finishAndReleaseAll();
    }

    @Test
    void completedBodyStopsManualRead() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(1024), probes.afterGate);
        ch.writeInbound(post("/upload"));
        assertNotNull(ch.readInbound());
        ch.writeInbound(new DefaultHttpContent(buf("ok")));
        ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
        assertTrue(ch.config().isAutoRead());

        int reads = probes.manualReads();
        ch.pipeline().fireChannelReadComplete();
        assertEquals(reads, probes.manualReads(), "请求体收齐后回到自动读，不再手动读取");
        ch.finishAndReleaseAll();
    }

    @Test
    void acceptsUnitWatermark() {
        ReadProbes probes = new ReadProbes();
        EmbeddedChannel ch = new EmbeddedChannel(probes.beforeGate, new InboundGateChannelHandler(1), probes.afterGate);
        ch.pipeline().fireChannelRead(post("/upload"));
        GateInboundHttpData carrier = (GateInboundHttpData) ch.readInbound();
        assertEquals(1, probes.manualReads(), "高水位为1是合法配置，头到达照常发起读取");

        ByteBuf data = buf("x");
        ch.pipeline().fireChannelRead(new DefaultHttpContent(data));
        ch.pipeline().fireChannelReadComplete();
        assertEquals(1, probes.manualReads(), "单字节即达高水位，停读");
        carrier.abort(new IllegalStateException("test end"));
        assertEquals(0, data.refCnt());
        ch.finishAndReleaseAll();
    }

    @Test
    void readSignalFromForeignThreadIsScheduledToEventLoop() throws Exception {
        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        try {
            EventExecutor eventLoop = group.next();
            DirectContext direct = new DirectContext(eventLoop);
            InboundGateChannelHandler gate = new InboundGateChannelHandler(8);
            gate.channelRead(direct.ctx, post("/upload"));
            GateInboundHttpData carrier = (GateInboundHttpData) direct.fired.getFirst();
            ByteBuf data = buf("12345678");
            gate.channelRead(direct.ctx, new DefaultHttpContent(data));
            gate.channelReadComplete(direct.ctx);
            assertEquals(1, direct.readThreads.size(), "队列达到高水位后停读");

            RecordingSubscriber subscriber = new RecordingSubscriber(false);
            carrier.receiveBody().subscribe(subscriber);
            // 主线程即非eventLoop线程：消费引发的读信号须提交eventLoop裁决
            subscriber.demand(1);
            assertEquals(1, subscriber.chunks.size());
            assertEquals(1, direct.readThreads.size(), "读信号不得在消费线程上裸改读控状态");

            // FIFO：本标记任务执行完时，先于它提交的读控任务必已执行
            eventLoop.submit(() -> {
            }).sync();
            assertEquals(2, direct.readThreads.size(), "读信号经eventLoop调度后恢复读取");
            assertTrue(eventLoop.inEventLoop(direct.readThreads.get(1)), "续读裁决发生在eventLoop线程");
            assertEquals(0, data.refCnt());
            carrier.abort(new IllegalStateException("test end"));
            direct.channel.finishAndReleaseAll();
        } finally {
            group.shutdownGracefully().sync();
        }
    }

    @Test
    void terminationSignalFromForeignThreadIsScheduledToEventLoop() throws Exception {
        DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
        try {
            EventExecutor eventLoop = group.next();
            DirectContext direct = new DirectContext(eventLoop);
            InboundGateChannelHandler gate = new InboundGateChannelHandler(1024);
            gate.channelRead(direct.ctx, post("/upload"));
            GateInboundHttpData carrier = (GateInboundHttpData) direct.fired.getFirst();
            assertFalse(direct.channel.config().isAutoRead());

            // 主线程即非eventLoop线程：终止信号须提交eventLoop恢复读控
            carrier.abort(new IllegalStateException("rejected"));
            assertFalse(direct.channel.config().isAutoRead(), "读控恢复不得在终止线程上裸改");

            eventLoop.submit(() -> {
            }).sync();
            assertTrue(direct.channel.config().isAutoRead(), "终止信号经eventLoop调度后恢复自动读");
            direct.channel.finishAndReleaseAll();
        } finally {
            group.shutdownGracefully().sync();
        }
    }

    /**
     * 直驱处理器用的上下文替身：executor 指向真实 eventLoop（嵌入式通道的 eventLoop
     * 恒判定当前线程在环内，走不到跨线程调度分支），channel 借用嵌入式通道的真实配置，
     * 读取与向下游派发分别记录所在线程与消息。
     */
    private static final class DirectContext {

        private final EmbeddedChannel channel = new EmbeddedChannel();
        private final List<Object> fired = new ArrayList<>();
        private final List<Thread> readThreads = new ArrayList<>();
        private final ChannelHandlerContext ctx;

        DirectContext(EventExecutor eventLoop) {
            ctx = (ChannelHandlerContext) Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[]{ChannelHandlerContext.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "executor" -> eventLoop;
                        case "channel" -> channel;
                        case "read" -> {
                            readThreads.add(Thread.currentThread());
                            yield null;
                        }
                        case "fireChannelRead" -> {
                            fired.add(args[0]);
                            yield proxy;
                        }
                        default -> {
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) {
                                yield false;
                            }
                            if (rt == int.class) {
                                yield 0;
                            }
                            yield null;
                        }
                    });
        }
    }

    /** 出站读取探针：记录经本处理器向通道头方向传播的读取次数 */
    private static final class ReadProbe extends ChannelOutboundHandlerAdapter {

        private int reads;

        @Override
        public void read(ChannelHandlerContext ctx) {
            reads++;
            ctx.read();
        }
    }

    /**
     * 读取探针对：门上游探针数到全部读取，门下游探针只数到通道级自动读取
     * （autoRead 为真时通道头在读取完成回调里发起的读取自管道尾向头传播，穿过两个探针），
     * 两者差值即入站门经 ctx.read() 发起的手动读取次数。
     */
    private static final class ReadProbes {

        private final ReadProbe beforeGate = new ReadProbe();
        private final ReadProbe afterGate = new ReadProbe();

        int manualReads() {
            return beforeGate.reads - afterGate.reads;
        }
    }

    /** 手动需求订阅者：onNext 内记录交付内容与组合分块形态，可选 retain 持有 */
    private static final class RecordingSubscriber extends BaseSubscriber<ByteBuf> {

        private final List<byte[]> chunks = new ArrayList<>();
        private final List<ByteBuf> retained = new ArrayList<>();
        private final boolean retainChunks;
        private boolean sawComposite;
        private boolean completed;

        RecordingSubscriber(boolean retainChunks) {
            this.retainChunks = retainChunks;
        }

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            request(0);
        }

        @Override
        protected void hookOnNext(ByteBuf buf) {
            sawComposite |= buf instanceof CompositeByteBuf;
            if (retainChunks) {
                retained.add(buf.retain());
            }
            byte[] arr = new byte[buf.readableBytes()];
            buf.readBytes(arr);
            chunks.add(arr);
        }

        @Override
        protected void hookOnComplete() {
            completed = true;
        }

        void demand(long n) {
            request(n);
        }
    }
}