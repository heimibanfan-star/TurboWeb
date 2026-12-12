package top.turboweb.http.orchestrator.parser;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import top.turboweb.http.server.inbound.GateInboundHttpData;
import top.turboweb.http.testkit.Carriers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpBodyConsumer} 的请求体阻塞消费契约：分块字节在交付回调内拷贝后移交、
 * 消费动作落在调用线程、需求量按一次一批给出，以及空体与异常终止的收场口径。
 */
class HttpBodyConsumerTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void nullBodyIsRejected() {
        NullPointerException fromChunks = assertThrows(NullPointerException.class,
                () -> HttpBodyConsumer.chunks(null));
        assertEquals("body can not be null", fromChunks.getMessage());
        NullPointerException fromReadAll = assertThrows(NullPointerException.class,
                () -> HttpBodyConsumer.readAll(null));
        assertEquals("body can not be null", fromReadAll.getMessage());
    }

    @Test
    void readAllConcatenatesChunksInArrivalOrder() {
        Flux<ByteBuf> body = Carriers.bodyOfChunks(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/x"),
                bytes("hel"), bytes("lo "), bytes("world"));
        assertArrayEquals(bytes("hello world"), HttpBodyConsumer.readAll(body));
    }

    @Test
    void emptyBodyYieldsEmptyArray() {
        Flux<ByteBuf> body = Carriers.bodyOfChunks(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/x"));
        assertArrayEquals(new byte[0], HttpBodyConsumer.readAll(body), "无请求体时取尽为空数组");
    }

    @Test
    void chunkBytesSurviveDeliveryRelease() {
        // 借用语义的钉：分块在交付回调返回后即被流释放，副本不受影响
        GateInboundHttpData carrier = Carriers.ofChunks(
                new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/x"), bytes("payload"));
        List<Integer> refCntAtDelivery = new ArrayList<>();
        List<byte[]> copies = new ArrayList<>();
        Flux<ByteBuf> body = carrier.receiveBody()
                .doOnNext(buf -> refCntAtDelivery.add(buf.refCnt()));

        for (byte[] chunk : HttpBodyConsumer.chunks(body)) {
            copies.add(chunk);
        }

        assertEquals(List.of(1), refCntAtDelivery, "交付回调内分块有效");
        assertEquals(1, copies.size());
        assertArrayEquals(bytes("payload"), copies.getFirst(), "副本在分块释放后仍可读");
        assertTrue(carrier.isTerminated(), "取尽后流结束，分块引用已由载体归还");
    }

    @Test
    void streamErrorPropagatesToConsumer() {
        IllegalStateException cause = new IllegalStateException("connection is closed");
        Flux<ByteBuf> body = Flux.error(cause);
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> HttpBodyConsumer.readAll(body));
        assertSame(cause, thrown, "流异常终止时以该异常抛出，不被包装");
    }

    @Test
    void demandIsOneBatchAtATime() {
        // 停等背压的钉：订阅只要一批，取用一批后才续订下一批
        AtomicLong demanded = new AtomicLong();
        Flux<ByteBuf> body = Flux.create(sink -> {
            sink.onRequest(demanded::addAndGet);
            sink.next(Unpooled.copiedBuffer(bytes("a")));
            sink.next(Unpooled.copiedBuffer(bytes("b")));
            sink.complete();
        }, FluxSink.OverflowStrategy.BUFFER);

        Iterator<byte[]> chunks = HttpBodyConsumer.chunks(body).iterator();

        assertEquals(1L, demanded.get(), "订阅只索取一批");
        assertArrayEquals(bytes("a"), chunks.next());
        assertEquals(2L, demanded.get(), "取用一批后才续订下一批");
        assertArrayEquals(bytes("b"), chunks.next());
        assertFalse(chunks.hasNext(), "请求体收齐后迭代正常结束");
    }

    @Test
    void chunksArrivingOnAnotherThreadAreConsumedOnCallingThread() throws InterruptedException {
        // 线程口径的钉：分块由入站侧线程入队交付，消费动作仍在调用线程执行
        Thread callingThread = Thread.currentThread();
        GateInboundHttpData carrier = Carriers.streaming(
                new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/x"));
        Thread producer = Thread.ofPlatform().name("body-producer").start(() -> {
            carrier.enqueue(Unpooled.copiedBuffer(bytes("hel")));
            carrier.enqueue(Unpooled.copiedBuffer(bytes("lo")));
            carrier.complete();
        });

        StringBuilder collected = new StringBuilder();
        for (byte[] chunk : HttpBodyConsumer.chunks(carrier.receiveBody())) {
            assertSame(callingThread, Thread.currentThread(), "消费动作在调用线程执行，不在入站侧线程");
            collected.append(new String(chunk, StandardCharsets.UTF_8));
        }
        producer.join(2000);

        assertEquals("hello", collected.toString(), "跨线程到达的分块按序拼为完整请求体");
        assertTrue(carrier.isTerminated(), "请求体收齐后流结束");
    }
}
