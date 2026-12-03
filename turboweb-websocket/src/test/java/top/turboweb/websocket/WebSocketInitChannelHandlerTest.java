package top.turboweb.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.server.application.ChannelAttributeKeys;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WebSocketInitChannelHandler} 的建造校验、升级请求识别与协议装配：
 * 升级请求完成握手后按“协议处理器、帧聚合处理器、分发处理器”的顺序追加处理器，
 * 分片消息聚合为完整消息后才回调业务；其余请求原样向后转发。
 */
class WebSocketInitChannelHandlerTest {

    private final RecordingWebSocketHandler business = new RecordingWebSocketHandler();

    private final DirectMicroTaskExecutor executor = new DirectMicroTaskExecutor();

    @Test
    void builderRejectsNullOrBlankPath() {
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                () -> WebSocketInitChannelHandler.builder().websocketPath("   "));
        assertEquals("websocketPath can not be blank", blank.getMessage());

        assertThrows(IllegalArgumentException.class,
                () -> WebSocketInitChannelHandler.builder().websocketPath(null));
        assertThrows(IllegalArgumentException.class,
                () -> WebSocketInitChannelHandler.builder().websocketPath(""));
    }

    @Test
    void builderRejectsNullHandler() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> WebSocketInitChannelHandler.builder().webSocketHandler(null));

        assertEquals("webSocketHandler can not be null", ex.getMessage());
    }

    @Test
    void builderRejectsNullExecutor() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> WebSocketInitChannelHandler.builder().microTaskExecutor(null));

        assertEquals("microTaskExecutor must not be null", ex.getMessage());
    }

    @Test
    void buildRequiresPath() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> WebSocketInitChannelHandler.builder().webSocketHandler(business).build());

        assertEquals("websocketPath can not be blank", ex.getMessage());
    }

    @Test
    void buildRequiresHandler() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> WebSocketInitChannelHandler.builder().websocketPath("/ws/.*").build());

        assertEquals("webSocketHandler can not be null", ex.getMessage());
    }

    @Test
    void buildKeepsInjectedExecutor() throws Exception {
        WebSocketInitChannelHandler handler = newHandler();

        assertSame(executor, TestSupport.executorOf(handler));
    }

    @Test
    void buildCreatesUnlimitedVirtualThreadExecutorByDefault() throws Exception {
        WebSocketInitChannelHandler handler = WebSocketInitChannelHandler.builder()
                .websocketPath("/ws/.*")
                .webSocketHandler(business)
                .build();

        MicroTaskExecutor created = TestSupport.executorOf(handler);
        assertInstanceOf(VirtualThreadMicroTaskExecutor.class, created);
        assertFalse(((VirtualThreadMicroTaskExecutor) created).isLimited(),
                "缺省执行器必须是非受限虚拟线程实现");
    }

    @Test
    void matchingUpgradeCompletesHandshakeAndInstallsDispatcher() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());

        channel.writeInbound(handshakeRequest("/ws/chat", "keep-alive, UPGRADE"));

        assertEquals(1, handlerCount(channel.pipeline(), WebSocketServerProtocolHandler.class));
        assertEquals(1, handlerCount(channel.pipeline(), WebSocketChannelHandler.class));

        ByteBuf response = channel.readOutbound();
        assertNotNull(response);
        String responseText = response.toString(CharsetUtil.US_ASCII);
        response.release();
        assertTrue(responseText.startsWith("HTTP/1.1 101"), responseText);

        assertEquals(List.of("open"), business.events);
        WebSocketSession session = business.lastSession;
        assertEquals("/ws/chat", session.path());
        assertEquals("WebSocket", session.headers().get(HttpHeaderNames.UPGRADE));

        TextWebSocketFrame frame = new TextWebSocketFrame("hello");
        channel.writeInbound(frame);

        assertEquals(List.of("open", "text"), business.events);
        assertEquals("hello", business.payloads.get(0));
        assertSame(session, business.lastSession);
        assertEquals(0, frame.refCnt());

        channel.finishAndReleaseAll();
    }

    @Test
    void aggregatorIsInstalledBetweenProtocolHandlerAndDispatcher() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());

        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        int protocol = pipelineIndex(channel.pipeline(), WebSocketServerProtocolHandler.class);
        int aggregator = pipelineIndex(channel.pipeline(), WebSocketFrameAggregator.class);
        int dispatcher = pipelineIndex(channel.pipeline(), WebSocketChannelHandler.class);
        assertTrue(protocol >= 0, "协议处理器必须已安装");
        assertTrue(aggregator > protocol, "聚合器必须位于协议处理器之后，聚合器位置：" + aggregator);
        assertTrue(dispatcher > aggregator, "分发器必须位于聚合器之后，分发器位置：" + dispatcher);

        channel.finishAndReleaseAll();
    }

    @Test
    void fragmentedTextMessageIsAggregatedIntoOneCallback() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        channel.writeInbound(new TextWebSocketFrame(false, 0, "你好"));
        assertEquals(List.of("open"), business.events, "首片到达时不得提前回调");

        channel.writeInbound(new ContinuationWebSocketFrame(false, 0, "，世"));
        assertEquals(List.of("open"), business.events, "消息未收完时不得回调");

        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, "界"));

        assertEquals(List.of("open", "text"), business.events, "分片消息只回调一次");
        assertEquals("你好，世界", business.payloads.get(0), "回调内容必须是拼合后的完整消息");

        channel.finishAndReleaseAll();
    }

    @Test
    void fragmentedBinaryMessageIsAggregatedIntoOneCallback() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        channel.writeInbound(new BinaryWebSocketFrame(false, 0,
                Unpooled.copiedBuffer(new byte[]{1, 2, 3})));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0,
                Unpooled.copiedBuffer(new byte[]{4, 5})));

        assertEquals(List.of("open", "binary"), business.events);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, (byte[]) business.payloads.get(0),
                "二进制回调内容必须是拼合后的完整字节");

        channel.finishAndReleaseAll();
    }

    @Test
    void fragmentBoundarySplittingUtf8CharacterDecodesWholeCharacter() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        // “中”的 UTF-8 编码为三个字节，在第二、三字节之间切开
        byte[] encoded = "中".getBytes(StandardCharsets.UTF_8);
        channel.writeInbound(new TextWebSocketFrame(false, 0, Unpooled.copiedBuffer(encoded, 0, 2)));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, Unpooled.copiedBuffer(encoded, 2, 1)));

        assertEquals("中", business.payloads.get(0), "跨片切开的字符必须整体解码，不得出现替换字符");

        channel.finishAndReleaseAll();
    }

    @Test
    void controlFrameBetweenFragmentsDoesNotBreakAggregation() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        channel.writeInbound(new TextWebSocketFrame(false, 0, "ab"));
        channel.writeInbound(new PingWebSocketFrame(Unpooled.copiedBuffer(new byte[]{9})));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, "cd"));

        assertEquals(1, business.events.stream().filter("text"::equals).count(), "分片消息只回调一次");
        assertEquals("abcd", business.payloads.getLast(), "控制帧插在分片之间不得截断消息");

        channel.finishAndReleaseAll();
    }

    @Test
    void clientPingIsAnsweredByFrameworkWithoutBusinessCallback() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));
        ByteBuf handshakeResponse = channel.readOutbound();
        assertNotNull(handshakeResponse);
        handshakeResponse.release();

        channel.writeInbound(new PingWebSocketFrame(Unpooled.copiedBuffer(new byte[]{9})));

        ByteBuf pong = channel.readOutbound();
        assertNotNull(pong, "入站ping必须由框架自动回送pong");
        assertEquals(0x8A, pong.getUnsignedByte(pong.readerIndex()), "出站帧必须是pong（FIN置位，opcode为0x0A）");
        assertEquals(1, pong.getUnsignedByte(pong.readerIndex() + 1), "pong载荷长度必须与ping一致");
        assertEquals(9, pong.getUnsignedByte(pong.readerIndex() + 2), "pong载荷必须回显ping的载荷");
        pong.release();

        assertEquals(List.of("open"), business.events, "入站ping不得触发业务回调");
        channel.finishAndReleaseAll();
    }

    @Test
    void clientPongReachesBusinessCallback() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        channel.writeInbound(new PongWebSocketFrame(Unpooled.copiedBuffer(new byte[]{4, 5})));

        assertEquals(List.of("open", "pong"), business.events, "入站pong必须回调业务");
        assertArrayEquals(new byte[]{4, 5}, (byte[]) business.payloads.get(0));
        channel.finishAndReleaseAll();
    }

    @Test
    void builderRejectsNonPositiveMaxMessageContentLength() {
        assertThrows(IllegalArgumentException.class, () -> WebSocketInitChannelHandler.builder()
                .maxMessageContentLength(0));
        assertThrows(IllegalArgumentException.class, () -> WebSocketInitChannelHandler.builder()
                .maxMessageContentLength(-1));
    }

    @Test
    void oversizedFragmentedMessageClosesChannelWithoutDispatch() {
        WebSocketInitChannelHandler handler = WebSocketInitChannelHandler.builder()
                .websocketPath("/ws/.*")
                .webSocketHandler(business)
                .microTaskExecutor(executor)
                .maxMessageContentLength(8)
                .build();
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), handler);
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        channel.writeInbound(new TextWebSocketFrame(false, 0, "1234"));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, "56789"));
        channel.runPendingTasks();

        assertFalse(channel.isOpen(), "单条消息超过上限必须关闭连接");
        assertEquals(List.of("open", "close"), business.events, "超限消息不得回调业务，关闭连接触发关闭回调");

        channel.finishAndReleaseAll();
    }

    @Test
    void handshakeCompleteMarksChannelIdleExempt() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());

        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        assertNotNull(channel.attr(ChannelAttributeKeys.IDLE_EXEMPT).get(),
                "握手完成移交长生命周期协议的连接必须落空闲豁免标记");
        channel.finishAndReleaseAll();
    }

    @Test
    void nonUpgradedRequestDoesNotMarkIdleExempt() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());

        channel.writeInbound(upgradeRequest(HttpMethod.GET, "/elsewhere", "websocket", "Upgrade"));

        assertNull(channel.attr(ChannelAttributeKeys.IDLE_EXEMPT).get(),
                "未完成协议移交的连接不落空闲豁免标记");
        channel.finishAndReleaseAll();
    }

    @Test
    void nonHandshakeUserEventIsForwardedWithoutOpeningSession() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));
        List<Object> events = new ArrayList<>();
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                events.add(evt);
                ctx.fireUserEventTriggered(evt);
            }
        });

        channel.pipeline().fireUserEventTriggered("custom-event");

        assertTrue(events.contains("custom-event"), "非握手完成事件必须继续向后传递");
        assertEquals(List.of("open"), business.events, "非握手完成事件不得再次触发 onOpen");

        channel.finishAndReleaseAll();
    }

    @Test
    void nonUpgradeRequestsAreForwardedWithoutInstallingHandlers() {
        assertForwardedOnly(upgradeRequest(HttpMethod.POST, "/ws/chat", "websocket", "Upgrade"));
        assertForwardedOnly(upgradeRequest(HttpMethod.GET, "/ws/chat", "h2c", "Upgrade"));
        assertForwardedOnly(upgradeRequest(HttpMethod.GET, "/ws/chat", "websocket", null));
        assertForwardedOnly(upgradeRequest(HttpMethod.GET, "/ws/chat", "websocket", "keep-alive"));
        assertForwardedOnly(upgradeRequest(HttpMethod.GET, "/elsewhere", "websocket", "Upgrade"));
    }

    @Test
    void existingProtocolHandlerIsNotDuplicatedAndNoDispatcherIsInstalled() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        channel.pipeline().addLast(new WebSocketServerProtocolHandler("/ws/chat"));

        channel.writeInbound(handshakeRequest("/ws/chat", "Upgrade"));

        assertEquals(1, handlerCount(channel.pipeline(), WebSocketServerProtocolHandler.class));
        assertEquals(0, handlerCount(channel.pipeline(), WebSocketChannelHandler.class));
        assertTrue(business.events.isEmpty(), "已存在协议处理器时不再追加分发处理器");

        ByteBuf response = channel.readOutbound();
        assertNotNull(response);
        String responseText = response.toString(CharsetUtil.US_ASCII);
        response.release();
        assertTrue(responseText.startsWith("HTTP/1.1 101"), responseText);

        channel.finishAndReleaseAll();
    }

    private WebSocketInitChannelHandler newHandler() {
        return WebSocketInitChannelHandler.builder()
                .websocketPath("/ws/.*")
                .webSocketHandler(business)
                .microTaskExecutor(executor)
                .build();
    }

    /**
     * 断言请求未被当作 websocket 升级：不追加协议处理器与分发处理器，
     * 请求以同一实例继续向后传递（引用由下游归还）。
     */
    private void assertForwardedOnly(FullHttpRequest request) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), newHandler());
        AtomicReference<Object> forwarded = new AtomicReference<>();
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                forwarded.set(msg);
                ReferenceCountUtil.release(msg);
            }
        });

        channel.writeInbound(request);

        assertEquals(0, handlerCount(channel.pipeline(), WebSocketServerProtocolHandler.class));
        assertEquals(0, handlerCount(channel.pipeline(), WebSocketChannelHandler.class));
        assertSame(request, forwarded.get(), "非升级请求必须原样向后转发");
        assertTrue(business.events.isEmpty());

        channel.finishAndReleaseAll();
    }

    private static FullHttpRequest handshakeRequest(String uri, String connection) {
        FullHttpRequest request = upgradeRequest(HttpMethod.GET, uri, "WebSocket", connection);
        request.headers()
                .set(HttpHeaderNames.SEC_WEBSOCKET_KEY, "dGhlIHNhbXBsZSBub25jZQ==")
                .set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, "13");
        return request;
    }

    private static FullHttpRequest upgradeRequest(HttpMethod method, String uri, String upgrade, String connection) {
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, uri);
        if (upgrade != null) {
            request.headers().set(HttpHeaderNames.UPGRADE, upgrade);
        }
        if (connection != null) {
            request.headers().set(HttpHeaderNames.CONNECTION, connection);
        }
        return request;
    }

    private static long handlerCount(ChannelPipeline pipeline, Class<?> type) {
        return pipeline.toMap().values().stream().filter(type::isInstance).count();
    }

    /**
     * 按 pipeline 顺序定位首个属于给定类型的处理器位置，未找到返回 -1。
     */
    private static int pipelineIndex(ChannelPipeline pipeline, Class<?> type) {
        List<String> names = pipeline.names();
        for (int i = 0; i < names.size(); i++) {
            ChannelHandler handler = pipeline.get(names.get(i));
            if (type.isInstance(handler)) {
                return i;
            }
        }
        return -1;
    }
}
