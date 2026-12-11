package top.turboweb.http.server.inbound;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GateInboundHttpData} 的载体契约直测：构造校验、单订阅、借用语义、
 * 需求累计与合并交付、队列字节记账、读信号与终止信号的触发口径。
 */
class GateInboundHttpDataTest {

    private static HttpRequest head() {
        return new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
    }

    private static ByteBuf buf(String text) {
        return Unpooled.buffer().writeBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] bytes(ByteBuf buf) {
        byte[] arr = new byte[buf.readableBytes()];
        buf.readBytes(arr);
        return arr;
    }

    @Test
    void constructorRejectsNullArguments() {
        HttpRequest head = head();
        Runnable noop = () -> {
        };
        NullPointerException headEx = assertThrows(NullPointerException.class,
                () -> new GateInboundHttpData(null, noop, noop));
        assertEquals("head must not be null", headEx.getMessage());
        NullPointerException readEx = assertThrows(NullPointerException.class,
                () -> new GateInboundHttpData(head, null, noop));
        assertEquals("readSignal must not be null", readEx.getMessage());
        NullPointerException terminationEx = assertThrows(NullPointerException.class,
                () -> new GateInboundHttpData(head, noop, null));
        assertEquals("terminationSignal must not be null", terminationEx.getMessage());
    }

    @Test
    void requestReturnsGivenHead() {
        HttpRequest head = head();
        GateInboundHttpData data = new GateInboundHttpData(head, () -> {
        }, () -> {
        });
        assertSame(head, data.request());
        assertFalse(data.isTerminated());
    }

    @Test
    void secondSubscriptionIsRejected() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        RecordingSubscriber first = new RecordingSubscriber(false);
        data.receiveBody().subscribe(first);
        RecordingSubscriber second = new RecordingSubscriber(false);
        data.receiveBody().subscribe(second);

        assertEquals(1, second.errors.size());
        assertInstanceOf(IllegalStateException.class, second.errors.getFirst());
        assertEquals("request body stream allows a single subscription", second.errors.getFirst().getMessage());
        assertTrue(first.errors.isEmpty());
    }

    @Test
    void subscribeAfterTerminationIsRejected() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        data.abort(new IllegalStateException("gone"));
        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);

        assertEquals(1, subscriber.errors.size());
        assertInstanceOf(IllegalStateException.class, subscriber.errors.getFirst());
    }

    @Test
    void enqueueAfterAbortReleasesChunk() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        data.abort(new IllegalStateException("gone"));
        ByteBuf late = buf("late");
        data.enqueue(late);
        assertEquals(0, late.refCnt());
        assertEquals(0, data.queuedBytes());
    }

    @Test
    void enqueueAfterCancelReleasesChunk() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.cancel();
        ByteBuf late = buf("late");
        data.enqueue(late);
        assertEquals(0, late.refCnt());
        assertEquals(0, data.queuedBytes());
    }

    @Test
    void queuedBodyReplayedAndCombinedOnSubscribe() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        ByteBuf a = buf("hello");
        ByteBuf b = buf("world");
        data.enqueue(a);
        data.enqueue(b);
        data.complete();

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(Long.MAX_VALUE);

        // 订阅前入队的分块订阅即交付，就绪多块合并为一个组合分块
        assertEquals(1, subscriber.chunks.size());
        assertTrue(subscriber.sawComposite);
        assertArrayEquals("helloworld".getBytes(StandardCharsets.UTF_8), subscriber.chunks.getFirst());
        assertTrue(subscriber.completed);
        assertEquals(0, a.refCnt());
        assertEquals(0, b.refCnt());
    }

    @Test
    void chunkReleasedAfterOnNextWithoutRetain() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        ByteBuf chunk = buf("borrow");
        data.enqueue(chunk);
        data.complete();

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        assertEquals(1, subscriber.chunks.size());
        // 未 retain：onNext 返回后载体即释放自身引用
        assertEquals(0, chunk.refCnt());
    }

    @Test
    void retainedChunkSurvivesAfterOnNext() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        ByteBuf chunk = buf("keep");
        data.enqueue(chunk);
        data.complete();

        RecordingSubscriber subscriber = new RecordingSubscriber(true);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        assertEquals(1, subscriber.retained.size());
        assertEquals(1, chunk.refCnt());
        subscriber.retained.forEach(ByteBuf::release);
        assertEquals(0, chunk.refCnt());
    }

    @Test
    void abortReleasesQueuedAndErrorsSubscriber() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, terminations::incrementAndGet);
        ByteBuf queued = buf("pending");
        data.enqueue(queued);
        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);

        IllegalStateException cause = new IllegalStateException("rejected");
        data.abort(cause);

        assertEquals(0, queued.refCnt());
        assertEquals(0, data.queuedBytes());
        assertEquals(1, subscriber.errors.size());
        assertSame(cause, subscriber.errors.getFirst());
        assertFalse(subscriber.completed);
        assertTrue(data.isTerminated());
        assertEquals(1, terminations.get());
    }

    @Test
    void abortWithoutSubscriberReleasesQueuedAndSignalsOnce() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, terminations::incrementAndGet);
        ByteBuf queued = buf("orphan");
        data.enqueue(queued);

        data.abort(new IllegalStateException("first"));
        data.abort(new IllegalStateException("second"));

        // 终止状态只迁移一次，重复 abort 不再触发终止信号
        assertEquals(0, queued.refCnt());
        assertEquals(0, data.queuedBytes());
        assertTrue(data.isTerminated());
        assertEquals(1, terminations.get());
    }

    @Test
    void cancelReleasesQueuedAndSignalsOnce() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, terminations::incrementAndGet);
        ByteBuf queued = buf("pending");
        data.enqueue(queued);
        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);

        subscriber.cancel();
        subscriber.cancel();

        assertEquals(0, queued.refCnt());
        assertEquals(0, data.queuedBytes());
        assertTrue(subscriber.errors.isEmpty());
        assertTrue(data.isTerminated());
        assertEquals(1, terminations.get());
    }

    @Test
    void normalCompletionDoesNotFireTerminationSignal() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, terminations::incrementAndGet);
        data.enqueue(buf("ok"));
        data.complete();

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(Long.MAX_VALUE);

        assertTrue(subscriber.completed);
        assertTrue(subscriber.errors.isEmpty());
        assertTrue(data.isTerminated());
        // 正常收齐不发终止信号，读控恢复由入站门自行感知
        assertEquals(0, terminations.get());
    }

    @Test
    void queuedBytesTracksPendingDelivery() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        data.enqueue(buf("abc"));
        data.enqueue(buf("defg"));
        assertEquals(7, data.queuedBytes());

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        // 合并交付一次取走全部就绪分块，未交付字节数归零
        assertEquals(1, subscriber.chunks.size());
        assertEquals(0, data.queuedBytes());
    }

    @Test
    void readSignalFiresPerDeliveryOnly() {
        AtomicInteger reads = new AtomicInteger();
        GateInboundHttpData data = new GateInboundHttpData(head(), reads::incrementAndGet, () -> {
        });
        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);

        data.enqueue(buf("a"));
        assertEquals(0, reads.get(), "无需求时入队不交付，不发读信号");
        subscriber.demand(1);
        assertEquals(1, reads.get());

        data.enqueue(buf("b"));
        subscriber.demand(1);
        assertEquals(2, reads.get());

        data.complete();
        assertTrue(subscriber.completed);
        assertEquals(2, reads.get(), "正常结束不发读信号");
    }

    @Test
    void demandSaturatesAtLongMaxValue() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(Long.MAX_VALUE);
        subscriber.demand(Long.MAX_VALUE);

        data.enqueue(buf("ok"));
        data.complete();

        // 需求累计溢出翻负会吞掉交付，饱和到 Long.MAX_VALUE 后仍正常交付
        assertEquals(1, subscriber.chunks.size());
        assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), subscriber.chunks.getFirst());
        assertTrue(subscriber.completed);
    }

    @Test
    void reentrantRequestInsideOnNextDeliversAll() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        List<byte[]> got = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();
        BaseSubscriber<ByteBuf> subscriber = new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(1);
            }

            @Override
            protected void hookOnNext(ByteBuf buf) {
                got.add(bytes(buf));
                // 交付回调内再请求：drain 重入守卫下由外层循环承接，不递归
                request(1);
            }

            @Override
            protected void hookOnComplete() {
                completed.set(true);
            }
        };
        data.enqueue(buf("a"));
        data.receiveBody().subscribe(subscriber);
        data.enqueue(buf("b"));
        data.enqueue(buf("c"));
        data.complete();

        assertEquals(3, got.size());
        assertArrayEquals("a".getBytes(StandardCharsets.UTF_8), got.get(0));
        assertArrayEquals("b".getBytes(StandardCharsets.UTF_8), got.get(1));
        assertArrayEquals("c".getBytes(StandardCharsets.UTF_8), got.get(2));
        assertTrue(completed.get());
    }

    @Test
    void batchCappedAtSixteenComponents() {
        GateInboundHttpData data = new GateInboundHttpData(head(), () -> {
        }, () -> {
        });
        List<ByteBuf> datas = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ByteBuf chunk = buf("x");
            datas.add(chunk);
            data.enqueue(chunk);
        }
        data.complete();

        RecordingSubscriber subscriber = new RecordingSubscriber(false);
        data.receiveBody().subscribe(subscriber);
        subscriber.demand(1);

        // 首批至多 16 个组件，余量留在队列
        assertEquals(1, subscriber.chunks.size());
        assertEquals(16, subscriber.chunks.getFirst().length);
        assertTrue(subscriber.sawComposite);
        assertFalse(subscriber.completed);
        assertEquals(4, data.queuedBytes());

        subscriber.demand(1);
        assertEquals(2, subscriber.chunks.size());
        assertEquals(4, subscriber.chunks.get(1).length);
        assertTrue(subscriber.completed);
        assertEquals(0, data.queuedBytes());
        datas.forEach(chunk -> assertEquals(0, chunk.refCnt()));
    }

    /** 手动需求订阅者：记录交付内容、组合分块形态、异常与结束，可选 retain 持有 */
    private static final class RecordingSubscriber extends BaseSubscriber<ByteBuf> {

        private final List<byte[]> chunks = new ArrayList<>();
        private final List<ByteBuf> retained = new ArrayList<>();
        private final List<Throwable> errors = new ArrayList<>();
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
            chunks.add(bytes(buf));
        }

        @Override
        protected void hookOnError(Throwable throwable) {
            errors.add(throwable);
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