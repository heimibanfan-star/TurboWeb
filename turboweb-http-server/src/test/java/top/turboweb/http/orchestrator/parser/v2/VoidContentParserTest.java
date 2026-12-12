package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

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

        assertNull(VoidContentParser.INSTANCE.parse(), "空块交付后仍无内容");
    }

    @Test
    void parseReturnsNullRegardlessOfOfferedChunks() {
        ByteBuf first = Unpooled.wrappedBuffer("a".getBytes(StandardCharsets.UTF_8));
        ByteBuf second = Unpooled.wrappedBuffer("b".getBytes(StandardCharsets.UTF_8));
        try {
            VoidContentParser.INSTANCE.offer(first);
            VoidContentParser.INSTANCE.offer(second);

            assertNull(VoidContentParser.INSTANCE.parse(), "交付多少分块都不聚合，内容恒为 null");
            assertNull(VoidContentParser.INSTANCE.parse(), "重复取内容仍为 null，不残留请求态");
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
}