package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import top.turboweb.http.server.inbound.GateInboundHttpData;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link HttpBodyFeed} 的严格核查：在行为锚之外，按协议正确性、内存安全、
 * 并发临界区安全、并发语义正确与健壮性五个维度钉住对抗性场景。
 *
 * <p>协议正确性——取消后补订不复活流、首个落定胜出、乱序落定不扰乱交付顺序与需求账目、
 * 大窗口不溢出、单订阅守卫以源错误信号落定；内存安全——以生产入站门载体钉住借用语义
 * （交付后载体即释放、喂入桥不 retain）、失败取消释放未交付分块、异常终止释放并落定；
 * 并发临界区——多线程同时落定凭据的补订线程安全、失败与完成竞态只落定一次、
 * 共享实例跨请求并发无串扰；并发语义——外部线程持续落定下的深流补订、
 * 生产载体跨线程补订的交付顺序与释放；健壮性——offer 与 parse 同步抛出经
 * 订阅者兜底落定并终止上游、空分块不挂起、万级内联交付不产生递归。</p>
 */
class HttpBodyFeedStrictTest {

    // ---------- 协议正确性 ----------

    @Test
    @DisplayName("取消后请求体异常终止：首个落定胜出，内容凭据保留消化失败原因")
    void lateBodyErrorAfterOfferFailureKeepsFirstCause() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(2).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        IllegalStateException offerFailure = new IllegalStateException("digest failed");
        parser.signals.get(0).completeExceptionally(offerFailure);

        // 取消后到达的终止信号被流丢弃，不得覆盖已落定的失败原因
        body.sink().error(new IllegalStateException("body broken"));

        assertSame(offerFailure, joinCause(content));
        assertEquals(0, parser.parseCalls);
        assertTrue(body.sink().isCancelled());
    }

    @Test
    @DisplayName("两份凭据并发异常落定：内容凭据只落定一次，取消幂等")
    void concurrentOfferFailuresSettleOnce() throws InterruptedException {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        IllegalStateException fa = new IllegalStateException("fail a");
        IllegalStateException fb = new IllegalStateException("fail b");
        CountDownLatch start = new CountDownLatch(1);
        Thread t1 = new Thread(() -> {
            await(start);
            parser.signals.get(0).completeExceptionally(fa);
        });
        Thread t2 = new Thread(() -> {
            await(start);
            parser.signals.get(1).completeExceptionally(fb);
        });
        t1.start();
        t2.start();
        start.countDown();
        t1.join();
        t2.join();

        Throwable cause = joinCause(content);
        assertTrue(cause == fa || cause == fb, "内容凭据应以两失败之一落定");
        assertTrue(body.sink().isCancelled());
        assertEquals(List.of("a", "b"), parser.received);
    }

    @Test
    @DisplayName("凭据乱序落定：交付顺序不变，需求账目按落定次数累加")
    void outOfOrderCompletionKeepsDeliveryOrderAndDemand() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(3).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        body.emit("c");
        // 乱序落定：第三、第一、第二份
        parser.signals.get(2).complete(null);
        parser.signals.get(0).complete(null);
        parser.signals.get(1).complete(null);
        body.emit("d");
        body.emit("e");

        assertEquals(List.of("a", "b", "c", "d", "e"), parser.received);
        assertEquals(3L, body.demands.get(0));
        assertEquals(4, body.demands.size());

        parser.signals.get(3).complete(null);
        parser.signals.get(4).complete(null);
        assertEquals(List.of(3L, 1L, 1L, 1L, 1L, 1L), body.demands);

        body.sink().complete();
        parser.content.complete("ok");
        assertEquals("ok", content.join());
        assertEquals(1, parser.parseCalls);
    }

    @Test
    @DisplayName("大窗口不溢出：初始需求为整型上限，补订照常")
    void largeWindowRequestsMaxWithoutOverflow() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content =
                new HttpBodyFeed(Integer.MAX_VALUE).feedAsync(parser, body.flux);

        assertEquals(Integer.MAX_VALUE, body.demands.get(0).longValue());
        body.emit("a");
        parser.signals.get(0).complete(null);
        body.sink().complete();
        parser.content.complete("v");

        assertEquals("v", content.join());
        assertEquals(1L, body.demands.get(1));
    }

    @Test
    @DisplayName("单订阅守卫：二次订阅以源错误信号落定，首个订阅不受影响")
    void secondSubscriptionSettlesWithSourceError() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData carrier = newCarrier(terminations);
        CompletableFuture<Object> first = new HttpBodyFeed().feedAsync(new ManualParser(), carrier.receiveBody());

        CompletableFuture<Object> second = new HttpBodyFeed().feedAsync(new ManualParser(), carrier.receiveBody());

        Throwable cause = joinCause(second);
        assertInstanceOf(IllegalStateException.class, cause);
        assertEquals("request body stream allows a single subscription", cause.getMessage());
        assertFalse(first.isDone());
    }

    // ---------- 内存安全（生产入站门载体） ----------

    @Test
    @DisplayName("借用语义：消化未决时交付分块已被载体释放，喂入桥不 retain")
    void deliveredChunksReleasedWhileDigestPending() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData carrier = newCarrier(terminations);
        ByteBuf a = buf("a");
        ByteBuf b = buf("b");
        ManualParser parser = new ManualParser();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, carrier.receiveBody());
        // 订阅后逐块入队，每次交付队列仅一块，不触发合并
        carrier.enqueue(a);
        carrier.enqueue(b);

        assertEquals(List.of("a", "b"), parser.received);
        assertFalse(parser.signals.get(0).isDone());
        // 载体在 onNext 返回后释放交付分块；喂入桥若 retain 则引用计数不为零
        assertEquals(0, a.refCnt());
        assertEquals(0, b.refCnt());

        parser.signals.get(0).complete(null);
        parser.signals.get(1).complete(null);
        carrier.complete();
        parser.content.complete("ok");
        assertEquals("ok", content.join());
        assertEquals(0, terminations.get());
    }

    @Test
    @DisplayName("失败取消：未交付分块由载体释放，终止信号恰触发一次")
    void failureCancelReleasesQueuedChunks() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData carrier = newCarrier(terminations);
        ByteBuf a = buf("a");
        ByteBuf b = buf("b");
        ByteBuf c = buf("c");
        ManualParser parser = new ManualParser();
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, carrier.receiveBody());
        // 订阅后逐块入队：首块即交付耗尽需求，后两块滞留队列
        carrier.enqueue(a);
        carrier.enqueue(b);
        carrier.enqueue(c);

        assertEquals(List.of("a"), parser.received);
        assertEquals(0, a.refCnt());
        assertEquals(1, b.refCnt());
        assertEquals(1, c.refCnt());

        IllegalStateException failure = new IllegalStateException("digest failed");
        parser.signals.get(0).completeExceptionally(failure);

        assertSame(failure, joinCause(content));
        assertEquals(0, b.refCnt());
        assertEquals(0, c.refCnt());
        assertEquals(1, terminations.get());
    }

    @Test
    @DisplayName("异常终止：未交付分块释放，内容凭据以终止原因落定")
    void abortReleasesQueuedAndSettlesContent() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData carrier = newCarrier(terminations);
        ByteBuf a = buf("a");
        ByteBuf b = buf("b");
        ManualParser parser = new ManualParser();
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, carrier.receiveBody());
        carrier.enqueue(a);
        carrier.enqueue(b);
        assertEquals(List.of("a"), parser.received);

        IllegalStateException bodyError = new IllegalStateException("body broken");
        carrier.abort(bodyError);

        assertSame(bodyError, joinCause(content));
        assertEquals(0, b.refCnt());
        assertEquals(1, terminations.get());
        assertEquals(0, parser.parseCalls);
    }

    // ---------- 并发临界区安全 ----------

    @Test
    @DisplayName("多线程同时落定凭据：补订线程安全，交付顺序与需求账目正确")
    void concurrentSignalCompletionFromManyThreads() throws InterruptedException {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        body.emit("c");
        body.emit("d");
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int index = i;
            Thread t = new Thread(() -> {
                await(start);
                parser.signals.get(index).complete(null);
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) {
            t.join();
        }

        body.emit("e");
        body.emit("f");
        parser.signals.get(4).complete(null);
        parser.signals.get(5).complete(null);

        assertEquals(List.of("a", "b", "c", "d", "e", "f"), parser.received);
        assertEquals(4L, body.demands.get(0));
        assertEquals(7, body.demands.size());
        for (int i = 1; i < body.demands.size(); i++) {
            assertEquals(1L, body.demands.get(i));
        }

        body.sink().complete();
        parser.content.complete("ok");
        assertEquals("ok", content.join());
    }

    @Test
    @DisplayName("失败与完成竞态：内容凭据只以失败落定，取消后不再交付")
    void failureCompletionRaceSettlesOnce() throws InterruptedException {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(2).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        IllegalStateException failure = new IllegalStateException("digest failed");
        CountDownLatch start = new CountDownLatch(1);
        Thread t1 = new Thread(() -> {
            await(start);
            parser.signals.get(0).completeExceptionally(failure);
        });
        Thread t2 = new Thread(() -> {
            await(start);
            parser.signals.get(1).complete(null);
        });
        t1.start();
        t2.start();
        start.countDown();
        t1.join();
        t2.join();

        assertSame(failure, joinCause(content));
        assertTrue(body.sink().isCancelled());
        body.emit("c");
        assertEquals(List.of("a", "b"), parser.received);
    }

    @Test
    @DisplayName("共享实例跨请求并发：各请求窗口与内容互不串扰")
    void sharedInstanceAcrossConcurrentRequests() throws InterruptedException {
        HttpBodyFeed shared = new HttpBodyFeed(2);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(8);
        for (int t = 0; t < 8; t++) {
            new Thread(() -> {
                try {
                    for (int i = 0; i < 20; i++) {
                        InlineParser parser = new InlineParser(null, CompletableFuture.completedFuture("v"));
                        Object result = shared.feed(parser, Flux.just(buf("a"), buf("b"), buf("c")));
                        assertEquals("v", result);
                        assertEquals(3, parser.offerCalls);
                    }
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    done.countDown();
                }
            }).start();
        }
        assertTrue(done.await(30, TimeUnit.SECONDS));
        assertTrue(errors.isEmpty(), "并发请求出现异常: " + errors);
    }

    // ---------- 并发语义正确 ----------

    @Test
    @DisplayName("外部线程持续落定深流：两百份交付按序收齐，收口恰一次")
    void stressReplenishFromWorkerThread() throws InterruptedException {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        for (int i = 0; i < 200; i++) {
            body.emit(String.valueOf(i));
        }
        body.sink().complete();

        Thread worker = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) {
                    int index = i;
                    awaitTrue(() -> parser.signals.size() > index, 10_000);
                    parser.signals.get(index).complete(null);
                }
            } catch (Throwable e) {
                errors.add(e);
            }
        });
        worker.start();
        worker.join(20_000);
        assertTrue(errors.isEmpty(), "补订线程异常: " + errors);
        awaitTrue(() -> parser.parseCalls > 0, 5_000);

        parser.content.complete("ok");
        assertEquals("ok", content.join());
        assertEquals(200, parser.received.size());
        for (int i = 0; i < 200; i++) {
            assertEquals(String.valueOf(i), parser.received.get(i));
        }
        assertEquals(1, parser.parseCalls);
    }

    @Test
    @DisplayName("生产载体跨线程补订：解析器线程落定驱动交付，按序收齐且分块全释放")
    void carrierReplenishFromParserThread() throws InterruptedException {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData carrier = newCarrier(terminations);
        List<ByteBuf> tracked = new ArrayList<>();
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            ByteBuf chunk = buf(String.valueOf(i));
            tracked.add(chunk);
            expected.append(i);
            carrier.enqueue(chunk);
        }

        ManualParser parser = new ManualParser();
        CompletableFuture<Object> content = new HttpBodyFeed(2).feedAsync(parser, carrier.receiveBody());
        carrier.complete();
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        // 就绪分块按合并上限交付，落定次数少于分块数；补订线程持续落定直至收口
        Thread worker = new Thread(() -> {
            try {
                int completed = 0;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (parser.parseCalls == 0) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("replenish timeout");
                    }
                    if (parser.signals.size() > completed) {
                        parser.signals.get(completed).complete(null);
                        completed++;
                    } else {
                        Thread.onSpinWait();
                    }
                }
            } catch (Throwable e) {
                errors.add(e);
            }
        });
        worker.start();
        worker.join(20_000);
        assertTrue(errors.isEmpty(), "补订线程异常: " + errors);
        awaitTrue(() -> parser.parseCalls > 0, 5_000);

        parser.content.complete("ok");
        assertEquals("ok", content.join());
        assertEquals(expected.toString(), String.join("", parser.received));
        for (ByteBuf chunk : tracked) {
            assertEquals(0, chunk.refCnt());
        }
        assertEquals(0, terminations.get());
        assertEquals(1, parser.parseCalls);
    }

    // ---------- 健壮性 ----------

    @Test
    @DisplayName("offer 同步抛出：经订阅者兜底落定原始原因并取消上游")
    void offerSyncThrowSettlesAndCancels() {
        IllegalStateException failure = new IllegalStateException("offer boom");
        HttpContentParser parser = new HttpContentParser() {
            @Override
            public CompletableFuture<Void> offer(ByteBuf chunk) {
                throw failure;
            }

            @Override
            public CompletableFuture<Object> parse() {
                return new CompletableFuture<>();
            }
        };
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed().feedAsync(parser, body.flux);

        body.emit("a");

        assertSame(failure, joinCause(content));
        assertTrue(body.sink().isCancelled());
    }

    @Test
    @DisplayName("parse 同步抛出：经订阅者兜底以原始原因落定")
    void parseSyncThrowSettles() {
        IllegalStateException failure = new IllegalStateException("parse boom");
        HttpContentParser parser = new HttpContentParser() {
            @Override
            public CompletableFuture<Void> offer(ByteBuf chunk) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Object> parse() {
                throw failure;
            }
        };
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed().feedAsync(parser, body.flux);

        body.sink().complete();

        assertSame(failure, joinCause(content));
    }

    @Test
    @DisplayName("空分块（违反协议的源）：以空指针落定，不挂起")
    void nullChunkSettlesWithoutHang() {
        Flux<ByteBuf> body = new Flux<>() {
            @Override
            public void subscribe(CoreSubscriber<? super ByteBuf> subscriber) {
                subscriber.onSubscribe(new Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                    }
                });
                subscriber.onNext(null);
            }
        };

        CompletableFuture<Object> content = new HttpBodyFeed().feedAsync(new ManualParser(), body);

        assertInstanceOf(NullPointerException.class, joinCause(content));
    }

    @Test
    @DisplayName("万级内联交付不产生递归：窗口 1 停等路径迭代收齐")
    void deepInlineStreamNoRecursion() {
        AtomicInteger terminations = new AtomicInteger();
        GateInboundHttpData carrier = newCarrier(terminations);
        InlineParser parser = new InlineParser(null, CompletableFuture.completedFuture("v"));
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, carrier.receiveBody());
        // 订阅后逐块入队，内联落定即时补订，每次交付队列仅一块，万份交付各不合并
        for (int i = 0; i < 10_000; i++) {
            carrier.enqueue(buf("x"));
        }
        carrier.complete();

        assertEquals("v", content.join());
        assertEquals(10_000, parser.offerCalls);
        assertEquals(0, terminations.get());
    }

    // ---------- 辅助 ----------

    /** 取凭据异常落定的原因：join 的完成异常包裹剥一层。 */
    private static Throwable joinCause(CompletableFuture<?> future) {
        CompletionException ex = assertThrows(CompletionException.class, future::join);
        return ex.getCause();
    }

    private static ByteBuf buf(String payload) {
        return Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 建立生产入站门载体：读信号空操作，终止信号计数。 */
    private static GateInboundHttpData newCarrier(AtomicInteger terminations) {
        return new GateInboundHttpData(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/"),
                () -> {
                }, terminations::incrementAndGet);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** 限时等待条件成立，超时抛断言错误。 */
    private static void awaitTrue(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within " + timeoutMillis + "ms");
            }
            Thread.onSpinWait();
        }
    }

    /** 手动解析器：offer 凭据由测试线程控制落定，记录交付载荷与收口、销毁调用次数。 */
    private static final class ManualParser implements HttpContentParser {

        final List<String> received = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<Void>> signals = new CopyOnWriteArrayList<>();
        final CompletableFuture<Object> content = new CompletableFuture<>();
        volatile int parseCalls;
        volatile int destroyCalls;

        @Override
        public CompletableFuture<Void> offer(ByteBuf chunk) {
            // 借用语义：只在调用内读取载荷，不持有分块引用
            received.add(chunk.toString(StandardCharsets.UTF_8));
            CompletableFuture<Void> signal = new CompletableFuture<>();
            signals.add(signal);
            return signal;
        }

        @Override
        public CompletableFuture<Object> parse() {
            parseCalls++;
            return content;
        }

        @Override
        public CompletableFuture<Void> destroy() {
            destroyCalls++;
            return CompletableFuture.completedFuture(null);
        }
    }

    /** 内联解析器：offer 即时落定（可预置失败原因），parse 返回预置凭据。 */
    private static final class InlineParser implements HttpContentParser {

        final Throwable offerFailure;
        final CompletableFuture<Object> parseResult;
        int offerCalls;
        int destroyCalls;

        InlineParser(Throwable offerFailure, CompletableFuture<Object> parseResult) {
            this.offerFailure = offerFailure;
            this.parseResult = parseResult;
        }

        @Override
        public CompletableFuture<Void> offer(ByteBuf chunk) {
            offerCalls++;
            return offerFailure == null
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.failedFuture(offerFailure);
        }

        @Override
        public CompletableFuture<Object> parse() {
            return parseResult;
        }

        @Override
        public CompletableFuture<Void> destroy() {
            destroyCalls++;
            return CompletableFuture.completedFuture(null);
        }
    }

    /** 手动热流：记录每次需求量，分块由测试线程经 sink 发射。 */
    private static final class ManualBody {

        final List<Long> demands = new CopyOnWriteArrayList<>();
        final AtomicReference<FluxSink<ByteBuf>> sinkRef = new AtomicReference<>();
        final Flux<ByteBuf> flux = Flux.create(sink -> {
            sinkRef.set(sink);
            sink.onRequest(demands::add);
        });

        void emit(String payload) {
            sinkRef.get().next(buf(payload));
        }

        FluxSink<ByteBuf> sink() {
            return sinkRef.get();
        }
    }
}