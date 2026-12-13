package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link VoidContentParser} 的空内容口径：收取分块不读不持，产出内容恒为 {@code null}。
 */
class VoidContentParserTest {

    @Test
    void offerLeavesChunkUntouched() {
        ByteBuf chunk = Unpooled.wrappedBuffer("hello".getBytes(StandardCharsets.UTF_8));
        try {
            VoidContentParser.INSTANCE.offer(chunk);

            assertEquals(1, chunk.refCnt(), "空内容不 retain 分块，释放义务仍归交付方");
            assertEquals(0, chunk.readerIndex(), "空内容不读取分块，读指针不动");
            assertEquals(5, chunk.readableBytes(), "分块可读字节原样保留");
        } finally {
            chunk.release();
        }
    }

    @Test
    void offerAcceptsEmptyChunk() {
        VoidContentParser.INSTANCE.offer(Unpooled.EMPTY_BUFFER);

        assertNull(VoidContentParser.INSTANCE.parse().join(), "空块交付后仍无内容");
    }

    @Test
    void parseReturnsNullRegardlessOfOfferedChunks() {
        ByteBuf first = Unpooled.wrappedBuffer("a".getBytes(StandardCharsets.UTF_8));
        ByteBuf second = Unpooled.wrappedBuffer("b".getBytes(StandardCharsets.UTF_8));
        try {
            VoidContentParser.INSTANCE.offer(first);
            VoidContentParser.INSTANCE.offer(second);

            assertNull(VoidContentParser.INSTANCE.parse().join(), "交付多少分块都不聚合，内容恒为 null");
            assertNull(VoidContentParser.INSTANCE.parse().join(), "重复取内容仍为 null，不残留请求态");
        } finally {
            first.release();
            second.release();
        }
    }

    @Test
    void instanceIsSharedAcrossCalls() {
        HttpContentParser first = VoidContentParser.INSTANCE;
        HttpContentParser second = VoidContentParser.INSTANCE;

        assertSame(first, second, "无请求态，单例跨请求共享");
    }

    @Test
    void offerReturnsAlreadyCompletedSignal() {
        ByteBuf chunk = Unpooled.wrappedBuffer("a".getBytes(StandardCharsets.UTF_8));
        try {
            CompletableFuture<Void> signal = VoidContentParser.INSTANCE.offer(chunk);

            assertTrue(signal.isDone(), "空内容无内部工作，交付即消化完毕，交付方可立即续订");
            assertFalse(signal.isCompletedExceptionally());
            assertSame(signal, VoidContentParser.INSTANCE.offer(chunk), "已完成凭据跨交付共用，不逐块新建");
        } finally {
            chunk.release();
        }
    }

    @Test
    void parseReturnsAlreadyCompletedSignal() {
        CompletableFuture<Object> content = VoidContentParser.INSTANCE.parse();

        assertTrue(content.isDone(), "空内容无收尾工作，取内容即落定");
        assertFalse(content.isCompletedExceptionally());
        assertNull(content.join(), "凭据落定的内容恒为 null");
        assertSame(content, VoidContentParser.INSTANCE.parse(), "已完成内容凭据跨调用共用，不逐次新建");
    }

    @Test
    void destroyReturnsSharedCompletedCredential() {
        CompletableFuture<Void> destroyed = VoidContentParser.INSTANCE.destroy();

        assertTrue(destroyed.isDone(), "空内容无资源可释放，销毁即落定");
        assertFalse(destroyed.isCompletedExceptionally());
        assertNull(destroyed.join());
        assertSame(destroyed, VoidContentParser.INSTANCE.destroy(), "已完成销毁凭据跨调用共用，不逐次新建");
        assertNull(VoidContentParser.INSTANCE.parse().join(), "销毁不改变单例的空内容口径，后续请求照常使用");
    }
}