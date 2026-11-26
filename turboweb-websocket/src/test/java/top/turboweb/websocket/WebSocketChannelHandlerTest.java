package top.turboweb.websocket;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.AttributeKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WebSocketChannelHandler} 的握手装配、帧分派与连接关闭：用同步执行器替身让分发在提交线程
 * 立即完成，逐帧核对业务回调、帧引用归还与异常传播；用手动推进的执行器替身核对关闭时的丢弃语义。
 */
class WebSocketChannelHandlerTest {

    /** 与主码一致的会话附件键（同名 AttributeKey 全局唯一） */
    private static final AttributeKey<WebSocketSession> SESSION_KEY =
            AttributeKey.valueOf("top.turboweb.websocket.session");

    /** 与主码一致的会话调度器附件键（同名 AttributeKey 全局唯一） */
    private static final AttributeKey<SessionWorkScheduler> SCHEDULER_KEY =
            AttributeKey.valueOf("top.turboweb.websocket.sessionWorkScheduler");

    private RecordingWebSocketHandler business;

    private DirectMicroTaskExecutor executor;

    private WebSocketChannelHandler handler;

    private EmbeddedChannel channel;

    @BeforeEach
    void setUp() {
        business = new RecordingWebSocketHandler();
        executor = new DirectMicroTaskExecutor();
        handler = new WebSocketChannelHandler(business, executor);
        channel = new EmbeddedChannel(handler);
    }

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
    }

    @Test
    void constructorRejectsNullExecutor() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new WebSocketChannelHandler(business, null));

        assertEquals("microTaskExecutor must not be null", ex.getMessage());
    }

    @Test
    void textFrameIsDispatchedWithSession() {
        WebSocketSession session = shakeHand();
        TextWebSocketFrame frame = new TextWebSocketFrame("hello");

        channel.writeInbound(frame);

        assertEquals(List.of("open", "text"), business.events);
        assertSame(session, business.lastSession);
        assertEquals("hello", business.payloads.get(0));
        assertEquals(1, executor.submissions);
        assertEquals(0, frame.refCnt(), "分发完成后帧引用必须归还");
    }

    @Test
    void binaryFrameIsDispatchedWithSession() {
        WebSocketSession session = shakeHand();
        BinaryWebSocketFrame frame = new BinaryWebSocketFrame(Unpooled.copiedBuffer(new byte[]{1, 2}));

        channel.writeInbound(frame);

        assertEquals(List.of("open", "binary"), business.events);
        assertSame(session, business.lastSession);
        assertArrayEquals(new byte[]{1, 2}, (byte[]) business.payloads.get(0));
        assertEquals(0, frame.refCnt());
    }

    @Test
    void pingFrameIsDispatchedWithSession() {
        WebSocketSession session = shakeHand();
        PingWebSocketFrame frame = new PingWebSocketFrame(Unpooled.copiedBuffer(new byte[]{3}));

        channel.writeInbound(frame);

        assertEquals(List.of("open", "ping"), business.events);
        assertSame(session, business.lastSession);
        assertArrayEquals(new byte[]{3}, (byte[]) business.payloads.get(0));
        assertEquals(0, frame.refCnt());
    }

    @Test
    void pongFrameIsDispatchedWithSession() {
        WebSocketSession session = shakeHand();
        PongWebSocketFrame frame = new PongWebSocketFrame(Unpooled.copiedBuffer(new byte[]{4}));

        channel.writeInbound(frame);

        assertEquals(List.of("open", "pong"), business.events);
        assertSame(session, business.lastSession);
        assertArrayEquals(new byte[]{4}, (byte[]) business.payloads.get(0));
        assertEquals(0, frame.refCnt());
    }

    @Test
    void unsupportedFrameIsIgnoredAndReleased() {
        shakeHand();
        ContinuationWebSocketFrame frame = new ContinuationWebSocketFrame(Unpooled.copiedBuffer(new byte[]{1}));

        channel.writeInbound(frame);

        assertEquals(List.of("open"), business.events, "文本、二进制、ping、pong 之外的帧不应触发业务回调");
        assertEquals(1, executor.submissions, "未知帧同样经执行器提交分派");
        assertEquals(0, frame.refCnt());
    }

    @Test
    void missingSessionClosesChannelAndThrows() {
        TextWebSocketFrame frame = new TextWebSocketFrame("hello");

        WebSocketException ex = assertThrows(WebSocketException.class, () -> channel.writeInbound(frame));

        assertEquals("websocket session does not exist", ex.getMessage());
        assertFalse(channel.isOpen(), "会话尚未建立时必须关闭管道");
        assertEquals(0, frame.refCnt());
        assertTrue(business.events.isEmpty(), "握手完成前即断开不回调open与close");
    }

    @Test
    void closeBeforeHandshakeDoesNotNotifyClose() {
        channel.close();

        assertTrue(business.events.isEmpty(), "握手完成前即断开的连接不回调open与close");
        assertNull(business.lastCloseThread, "未建立会话的连接不执行关闭回调");
    }

    @Test
    void rejectedSubmissionReleasesFrameWithoutDispatch() {
        executor.accept = false;
        shakeHand();
        TextWebSocketFrame frame = new TextWebSocketFrame("hello");

        channel.writeInbound(frame);

        assertEquals(List.of("open"), business.events, "未被受理的任务不得执行业务回调");
        assertEquals(1, executor.submissions);
        assertEquals(0, frame.refCnt(), "未受理路径同样要归还帧引用");
    }

    @Test
    void handlerFailurePropagatesAndReleasesFrame() {
        business.failOnText = true;
        shakeHand();
        TextWebSocketFrame frame = new TextWebSocketFrame("hello");

        assertThrows(IllegalStateException.class, () -> channel.writeInbound(frame));

        assertEquals(0, frame.refCnt(), "业务回调抛异常后帧引用同样要归还");
    }

    @Test
    void channelInactiveNotifiesCloseClearsAttachmentsAndPropagates() {
        WebSocketSession session = shakeHand();
        AtomicBoolean downstreamInactive = new AtomicBoolean();
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelInactive(ChannelHandlerContext ctx) {
                downstreamInactive.set(true);
            }
        });

        channel.close();

        assertEquals(List.of("open", "close"), business.events);
        assertSame(session, business.lastSession);
        assertNull(channel.attr(SESSION_KEY).get(), "关闭后会话附件必须摘除");
        assertNull(channel.attr(SCHEDULER_KEY).get(), "关闭后调度器附件必须摘除");
        assertTrue(downstreamInactive.get(), "连接关闭事件必须继续向后传递");
    }

    @Test
    void sameSessionFramesSubmitOneAtATime() {
        ManualMicroTaskExecutor manual = new ManualMicroTaskExecutor();
        WebSocketChannelHandler manualHandler = new WebSocketChannelHandler(business, manual);
        EmbeddedChannel manualChannel = new EmbeddedChannel(manualHandler);
        try {
            shakeHand(manualHandler, manualChannel);

            manualChannel.writeInbound(new TextWebSocketFrame("first"));
            manualChannel.writeInbound(new TextWebSocketFrame("second"));

            assertEquals(1, manual.pendingTasks(), "第二帧必须等待第一帧完成，不得并发提交");
            manual.runNext();
            assertEquals(List.of("open", "text"), business.events);
            manual.runNext();

            assertEquals(List.of("open", "text", "text"), business.events);
            assertEquals(List.of("first", "second"), business.payloads);
        } finally {
            manualChannel.finishAndReleaseAll();
        }
    }

    @Test
    void closeDropsPendingFrameAndNotifiesImmediately() {
        ManualMicroTaskExecutor manual = new ManualMicroTaskExecutor();
        WebSocketChannelHandler manualHandler = new WebSocketChannelHandler(business, manual);
        EmbeddedChannel manualChannel = new EmbeddedChannel(manualHandler);
        try {
            WebSocketSession session = shakeHand(manualHandler, manualChannel);
            TextWebSocketFrame inFlight = new TextWebSocketFrame("first");
            TextWebSocketFrame pending = new TextWebSocketFrame("second");
            manualChannel.writeInbound(inFlight);
            manualChannel.writeInbound(pending);

            manualChannel.close();

            assertEquals(List.of("open", "close"), business.events, "关闭回调立即触发，不等待在途消息");
            assertSame(session, business.lastSession);
            assertEquals(0, pending.refCnt(), "尚未开始处理的挂起帧随关闭丢弃并归还引用");
            assertEquals(1, manual.pendingTasks(), "在途帧仍由执行器执行，关闭不打断");

            manual.runNext();

            assertEquals(List.of("open", "close", "text"), business.events, "在途帧照常执行完毕");
            assertEquals(List.of("first"), business.payloads);
            assertEquals(0, manual.pendingTasks(), "丢弃的挂起帧不得再提交给执行器");
            assertEquals(0, inFlight.refCnt());
        } finally {
            manualChannel.finishAndReleaseAll();
        }
    }

    @Test
    void closeCallbackRunsOnEventLoopThreadWhenExecutorRejects() {
        shakeHand();
        channel.writeInbound(new TextWebSocketFrame("hello"));
        executor.accept = false;

        channel.close();

        assertEquals(List.of("open", "text", "close"), business.events, "执行器拒绝受理时关闭回调仍须执行且仅一次");
        assertSame(Thread.currentThread(), business.lastCloseThread, "关闭回调应在事件循环线程执行");
    }

    @Test
    void closeCallbackRunsOnceWhenExecutorNeverAccepted() {
        executor.accept = false;
        shakeHand();
        TextWebSocketFrame frame = new TextWebSocketFrame("hello");
        channel.writeInbound(frame);

        channel.close();

        assertEquals(List.of("open", "close"), business.events, "执行器全程拒绝时关闭回调仍须执行且仅一次");
        assertEquals(0, frame.refCnt());
    }

    @Test
    void channelInactiveClosesScheduler() {
        ManualMicroTaskExecutor manual = new ManualMicroTaskExecutor();
        WebSocketChannelHandler manualHandler = new WebSocketChannelHandler(business, manual);
        EmbeddedChannel manualChannel = new EmbeddedChannel(manualHandler);
        try {
            shakeHand(manualHandler, manualChannel);
            TextWebSocketFrame inFlight = new TextWebSocketFrame("first");
            manualChannel.writeInbound(inFlight);
            SessionWorkScheduler scheduler = manualChannel.attr(SCHEDULER_KEY).get();
            assertNotNull(scheduler, "握手完成必须一并建立会话调度器");

            manualChannel.close();

            TextWebSocketFrame late = new TextWebSocketFrame("late");
            scheduler.schedule(late);

            assertEquals(1, late.refCnt(), "关闭后提交的帧只归还调度器自持的引用，提交方引用仍持有");
            assertEquals(List.of("open", "close"), business.events, "关闭后提交的帧不得执行");
            manual.runNext();
            assertEquals(List.of("open", "close", "text"), business.events);
            late.release();
        } finally {
            manualChannel.finishAndReleaseAll();
        }
    }

    @Test
    void handshakeNoticeCreatesStandardSessionAndInvokesOpen() {
        HttpHeaders headers = new DefaultHttpHeaders().add("X-Request", "1");
        ChannelHandlerContext ctx = channel.pipeline().context(handler);

        handler.noticeFinishShakeHand(ctx,
                new WebSocketServerProtocolHandler.HandshakeComplete("/ws/chat", headers, null));

        assertEquals(List.of("open"), business.events);
        WebSocketSession opened = business.lastSession;
        assertInstanceOf(StandardWebSocketSession.class, opened);
        assertEquals("/ws/chat", opened.path());
        assertSame(headers, opened.headers());
        assertSame(opened, channel.attr(SESSION_KEY).get());
        assertNotNull(channel.attr(SCHEDULER_KEY).get(), "握手完成必须一并建立会话调度器");

        TextWebSocketFrame frame = new TextWebSocketFrame("hello");
        channel.writeInbound(frame);

        assertEquals(List.of("open", "text"), business.events);
        assertSame(opened, business.lastSession, "后续帧必须使用握手时建立的会话");
        assertEquals("hello", business.payloads.get(0));
        assertEquals(0, frame.refCnt());
    }

    /**
     * 在当前管道上完成一次握手；返回握手建立的会话。
     */
    private WebSocketSession shakeHand() {
        return shakeHand(handler, channel);
    }

    /**
     * 在指定处理器的管道上完成一次握手；返回握手建立的会话。
     *
     * @param target        目标处理器
     * @param targetChannel 目标管道
     */
    private WebSocketSession shakeHand(WebSocketChannelHandler target, EmbeddedChannel targetChannel) {
        target.noticeFinishShakeHand(targetChannel.pipeline().context(target),
                new WebSocketServerProtocolHandler.HandshakeComplete("/ws/chat", new DefaultHttpHeaders(), null));
        return business.lastSession;
    }
}