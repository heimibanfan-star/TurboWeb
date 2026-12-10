package top.turboweb.http.server.channel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import top.turboweb.http.server.inbound.StreamInBoundHttpData;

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