package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link HttpBodyFeed} 的行为锚：滑动窗口背压契约——构造窗口校验、缺省窗口、
 * 初始需求等于窗口、每份消化完成补订一份、窗口 1 退化为停等、外部线程落定凭据的补订承接；
 * 失败传播契约——消化失败取消订阅并以原始原因落定、完成异常包裹剥一层、无根因不剥、
 * 请求体异常终止与收口失败同径落定；阻塞变体的异常口径——运行时异常与错误直抛、
 * 受检异常保留完成异常包裹；资源归属——喂入桥无论成败不销毁解析器。
 */
class HttpBodyFeedTest {

    @Test
    @DisplayName("构造器拒绝小于 1 的窗口")
    void constructorRejectsNonPositiveWindow() {
        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class, () -> new HttpBodyFeed(0));
        assertEquals("window must be at least 1", e1.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new HttpBodyFeed(-1));
    }

    @Test
    @DisplayName("缺省窗口为 4：订阅即请求 4 份交付")
    void defaultWindowRequestsFourOnSubscribe() {
        assertEquals(4, HttpBodyFeed.DEFAULT_WINDOW);
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();

        new HttpBodyFeed().feedAsync(parser, body.flux);

        assertEquals(List.of(4L), body.demands);
    }

    @Test
    @DisplayName("初始需求等于窗口：凭据未落定不补订，窗口份交付同时在途")
    void initialDemandEqualsWindowWithoutReplenishUntilCompletion() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();

        new HttpBodyFeed(3).feedAsync(parser, body.flux);
        body.emit("a");
        body.emit("b");

        assertEquals(List.of("a", "b"), parser.received);
        assertEquals(2, parser.signals.size());
        assertFalse(parser.signals.get(0).isDone());
        assertEquals(List.of(3L), body.demands);
    }

    @Test
    @DisplayName("每份消化完成补订一份：总需求恒为窗口加已完成份数")
    void replenishOnePerCompletionKeepsWindow() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(2).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        parser.signals.get(0).complete(null);
        assertEquals(List.of(2L, 1L), body.demands);

        body.emit("c");
        assertEquals(List.of("a", "b", "c"), parser.received);
        parser.signals.get(1).complete(null);
        parser.signals.get(2).complete(null);
        assertEquals(List.of(2L, 1L, 1L, 1L), body.demands);

        body.sink().complete();
        assertEquals(1, parser.parseCalls);
        parser.content.complete("ok");
        assertEquals("ok", content.join());
        assertEquals(0, parser.destroyCalls);
    }

    @Test
    @DisplayName("窗口 1 退化为停等：上一份凭据未落定不交付下一份")
    void windowOneDegradesToStopAndWait() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        assertEquals(List.of("a"), parser.received);

        parser.signals.get(0).complete(null);
        assertEquals(List.of("a", "b"), parser.received);

        parser.signals.get(1).complete(null);
        body.sink().complete();
        parser.content.complete("done");
        assertEquals("done", content.join());
    }

    @Test
    @DisplayName("窗口 1 内联消化：交付循环内迭代补订收齐多元素")
    void windowOneInlineDigestCollectsAll() {
        InlineParser parser = new InlineParser(null, CompletableFuture.completedFuture("v"));

        assertEquals("v", new HttpBodyFeed(1).feed(parser, Flux.just(buf("a"), buf("b"), buf("c"))));
        assertEquals(3, parser.offerCalls);
    }

    @Test
    @DisplayName("凭据在外部线程落定：补订与后续交付在该线程承接")
    void replenishmentFromForeignThread() throws InterruptedException {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        assertEquals(List.of("a"), parser.received);

        Thread worker = new Thread(() -> parser.signals.get(0).complete(null));
        worker.start();
        worker.join();
        assertEquals(List.of("a", "b"), parser.received);

        parser.signals.get(1).complete(null);
        body.sink().complete();
        parser.content.complete("ok");
        assertEquals("ok", content.join());
    }

    @Test
    @DisplayName("消化失败：取消订阅、以原始原因落定，多份在途不再交付")
    void offerFailureCancelsSubscriptionWithInFlightChunks() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);

        body.emit("a");
        body.emit("b");
        IllegalStateException failure = new IllegalStateException("digest failed");
        parser.signals.get(0).completeExceptionally(failure);

        assertSame(failure, joinCause(content));
        assertTrue(body.sink().isCancelled());
        body.emit("c");
        assertEquals(List.of("a", "b"), parser.received);
        assertEquals(0, parser.destroyCalls);
    }

    @Test
    @DisplayName("消化凭据带完成异常包裹：剥一层以原始原因落定")
    void offerFailureUnwrapsCompletionException() {
        IllegalStateException original = new IllegalStateException("wrapped");
        HttpContentParser parser = new HttpContentParser() {
            @Override
            public CompletableFuture<Void> offer(ByteBuf chunk) {
                // 依赖阶段内抛出制造完成异常包裹，钉住解包真分支
                return CompletableFuture.completedFuture(null).thenRun(() -> {
                    throw new CompletionException(original);
                });
            }

            @Override
            public CompletableFuture<Object> parse() {
                return new CompletableFuture<>();
            }
        };
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, body.flux);

        body.emit("a");

        assertSame(original, joinCause(content));
        assertTrue(body.sink().isCancelled());
    }

    @Test
    @DisplayName("完成异常无根因时不剥：以完成异常自身落定")
    void completionExceptionWithoutCauseIsKept() {
        CompletionException bare = new CompletionException((Throwable) null);
        HttpContentParser parser = new HttpContentParser() {
            @Override
            public CompletableFuture<Void> offer(ByteBuf chunk) {
                return CompletableFuture.completedFuture(null).thenRun(() -> {
                    throw bare;
                });
            }

            @Override
            public CompletableFuture<Object> parse() {
                return new CompletableFuture<>();
            }
        };
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(1).feedAsync(parser, body.flux);

        body.emit("a");

        CompletionException thrown = assertThrows(CompletionException.class, content::join);
        assertSame(bare, thrown);
    }

    @Test
    @DisplayName("非完成异常的包裹不剥：带根因的运行时异常以外层自身落定")
    void nonCompletionExceptionWrapperIsPreserved() {
        // 钉住 unwrap 只剥 CompletionException：其他包裹类型即便带根因也原样保留
        IllegalStateException outer = new IllegalStateException("outer", new IOException("inner"));
        InlineParser parser = new InlineParser(outer, new CompletableFuture<>());

        CompletableFuture<Object> content = new HttpBodyFeed().feedAsync(parser, Flux.just(buf("a")));

        assertSame(outer, joinCause(content));
    }

    @Test
    @DisplayName("请求体异常终止：以终止原因落定内容凭据，不收口")
    void bodyErrorSettlesContent() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);

        IllegalStateException failure = new IllegalStateException("body broken");
        body.sink().error(failure);

        assertSame(failure, joinCause(content));
        assertEquals(0, parser.parseCalls);
    }

    @Test
    @DisplayName("收口失败：parse 凭据异常以原始原因落定")
    void parseFailureSettlesContent() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);

        body.sink().complete();
        assertEquals(1, parser.parseCalls);
        IllegalStateException failure = new IllegalStateException("parse failed");
        parser.content.completeExceptionally(failure);

        assertSame(failure, joinCause(content));
    }

    @Test
    @DisplayName("无内容产出：凭据以 null 正常落定")
    void nullContentPassesThrough() {
        ManualParser parser = new ManualParser();
        ManualBody body = new ManualBody();
        CompletableFuture<Object> content = new HttpBodyFeed(4).feedAsync(parser, body.flux);

        body.sink().complete();
        parser.content.complete(null);

        assertNull(content.join());
    }

    @Test
    @DisplayName("空参数即时拒绝")
    void nullArgumentsRejected() {
        HttpBodyFeed feed = new HttpBodyFeed();
        assertThrows(NullPointerException.class, () -> feed.feedAsync(null, Flux.just(buf("a"))));
        assertThrows(NullPointerException.class, () -> feed.feedAsync(new ManualParser(), null));
        assertThrows(NullPointerException.class, () -> feed.feed(null, Flux.just(buf("a"))));
        assertThrows(NullPointerException.class, () -> feed.feed(new ManualParser(), null));
    }

    @Test
    @DisplayName("订阅建立同步抛出：以原始原因落定凭据")
    void subscribeThrowSettlesContent() {
        IllegalStateException failure = new IllegalStateException("subscribe boom");
        Flux<ByteBuf> body = new Flux<>() {
            @Override
            public void subscribe(CoreSubscriber<? super ByteBuf> subscriber) {
                // 订阅建立同步外抛，钉住订阅期兜底落定
                throw failure;
            }
        };

        CompletableFuture<Object> content = new HttpBodyFeed().feedAsync(new ManualParser(), body);

        assertSame(failure, joinCause(content));
    }

    @Test
    @DisplayName("阻塞变体：多元素流逐块收齐取内容，不销毁解析器")
    void feedCollectsMultiElementStream() {
        InlineParser parser = new InlineParser(null, CompletableFuture.completedFuture("value"));

        Object content = new HttpBodyFeed().feed(parser, Flux.just(buf("a"), buf("b"), buf("c")));

        assertEquals("value", content);
        assertEquals(3, parser.offerCalls);
        assertEquals(0, parser.destroyCalls);
    }

    @Test
    @DisplayName("阻塞变体：运行时异常按原始类型外抛")
    void feedRethrowsRuntimeException() {
        IllegalStateException failure = new IllegalStateException("runtime");
        InlineParser parser = new InlineParser(failure, new CompletableFuture<>());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> new HttpBodyFeed().feed(parser, Flux.just(buf("a"))));
        assertSame(failure, thrown);
    }

    @Test
    @DisplayName("阻塞变体：错误按原始类型外抛")
    void feedRethrowsError() {
        AssertionError failure = new AssertionError("error");
        InlineParser parser = new InlineParser(failure, new CompletableFuture<>());

        AssertionError thrown = assertThrows(AssertionError.class,
                () -> new HttpBodyFeed().feed(parser, Flux.just(buf("a"))));
        assertSame(failure, thrown);
    }

    @Test
    @DisplayName("阻塞变体：受检异常保留完成异常包裹")
    void feedKeepsCompletionExceptionForChecked() {
        IOException failure = new IOException("checked");
        InlineParser parser = new InlineParser(failure, new CompletableFuture<>());

        CompletionException thrown = assertThrows(CompletionException.class,
                () -> new HttpBodyFeed().feed(parser, Flux.just(buf("a"))));
        assertSame(failure, thrown.getCause());
    }

    /** 取凭据异常落定的原因：join 的完成异常包裹剥一层。 */
    private static Throwable joinCause(CompletableFuture<?> future) {
        CompletionException ex = assertThrows(CompletionException.class, future::join);
        return ex.getCause();
    }

    private static ByteBuf buf(String payload) {
        return Unpooled.wrappedBuffer(payload.getBytes(StandardCharsets.UTF_8));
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
