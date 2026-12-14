package top.turboweb.http.server.channel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Frame;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2StreamFrameToHttpObjectCodec;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.http.context.HttpContext;
import top.turboweb.http.middleware.Middleware;
import top.turboweb.http.orchestrator.ExceptionHandlerManager;
import top.turboweb.http.orchestrator.HttpCorsConfig;
import top.turboweb.http.orchestrator.RequestOrchestrator;
import top.turboweb.http.orchestrator.ResultToMessageHandler;
import top.turboweb.http.orchestrator.parser.v2.FormContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParserManager;
import top.turboweb.http.orchestrator.parser.v2.JsonContentParserFactory;
import top.turboweb.http.orchestrator.writer.ResponseMessageWriter;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.session.BackHoleSessionManager;
import top.turboweb.http.testkit.Stubs;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HTTP/2 子流管道的 HEAD 响应协议锚：按服务器装配口径把流编解码（服务端方向）、入站门、
 * 定序处理器与编排处理器串成子流管道，业务返回经真实编排器与响应写出器落到编解码器，
 * 再以出站帧断言协议形态。
 * <p>HEAD 响应的结束由 END_STREAM 表达且不带消息体数据，首部帧保留完整响应体长度；
 * 同一管线上等价 GET 照常写出消息体数据帧，证明 HEAD 断言非空转；
 * 流式响应的 HEAD 不订阅事件流，只写首部与结束帧。
 */
class HeadResponseHttp2PipelineTest {

    /** 固定返回值中间件：业务返回值由用例给定，经编排器装配为响应消息 */
    private static final class FixedResultMiddleware extends Middleware {

        private final Object result;

        private FixedResultMiddleware(Object result) {
            this.result = result;
        }

        @Override
        public Object invoke(HttpContext ctx) {
            return result;
        }
    }

    /** 解析器资源视图：以内置空间登记同步卸载执行器，供内置解析器工厂按名取用 */
    private static ResourceProvider parserResourceProvider() {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, Stubs.directExecutor());
        return new ResourceManager.Builder().build(builtins);
    }

    /** 装配九组件齐备的真实编排器：同步微任务执行器，业务返回值由入参给定 */
    private static RequestOrchestrator orchestrator(Object result) {
        return RequestOrchestrator.builder()
                .middleware(new FixedResultMiddleware(result))
                .resourceManager(testResourceManager(Stubs.directExecutor()))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())
                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(new HttpContentParserManager(StandardCharsets.UTF_8,
                        List.of(new FormContentParserFactory(), new JsonContentParserFactory()), parserResourceProvider()))
                .build();
    }

    /** 测试资源管理器：内置空间登记给定微任务执行器与独立虚拟线程卸载执行器（实例判重禁同实例双登记） */
    private static ResourceManager testResourceManager(MicroTaskExecutor executor) {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.MICRO_TASK_EXECUTOR, executor);
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL,
                VirtualThreadMicroTaskExecutor.ofUnlimited("test-task-offload"));
        return new ResourceManager.Builder().build(builtins);
    }

    /** 测试资源管理器：内置空间只登记同步卸载执行器，供响应消息写出器按名获取 */
    private static ResourceManager writerResourceManager() {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, Stubs.directExecutor());
        return new ResourceManager.Builder().build(builtins);
    }

    /** 装配 http2 子流管道：流编解码与入站门在前，定序与编排在后，与服务器装配次序一致 */
    private static EmbeddedChannel pipeline(Object result) {
        return new EmbeddedChannel(
                new Http2StreamFrameToHttpObjectCodec(true),
                new InboundGateChannelHandler(2048),
                new SequencerChannelHandler(16),
                OrchestrationChannelHandler.builder().orchestrator(orchestrator(result)).build());
    }

    private static FullHttpRequest request(HttpMethod method, String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, uri);
    }

    /** 读尽出站帧：解出的每一帧都必须是 http2 帧 */
    private static List<Http2Frame> readFrames(EmbeddedChannel channel) {
        List<Http2Frame> frames = new ArrayList<>();
        Object out;
        while ((out = channel.readOutbound()) != null) {
            frames.add(assertInstanceOf(Http2Frame.class, out));
        }
        return frames;
    }

    @Test
    void headResponseEndsStreamWithoutBodyData() {
        EmbeddedChannel channel = pipeline("ok");

        channel.writeInbound(request(HttpMethod.HEAD, "/h2/head"));

        List<Http2Frame> frames = readFrames(channel);
        assertEquals(2, frames.size(), "HEAD 响应只写首部帧与结束帧");
        Http2HeadersFrame headers = assertInstanceOf(Http2HeadersFrame.class, frames.get(0));
        assertEquals("200", String.valueOf(headers.headers().get(":status")), "HEAD 与等价 GET 状态一致");
        assertEquals("2", String.valueOf(headers.headers().get("content-length")),
                "Content-Length 取完整响应体长度，不按空体改写");
        assertFalse(headers.isEndStream(), "首部帧不宣告流结束");
        Http2DataFrame data = assertInstanceOf(Http2DataFrame.class, frames.get(1));
        assertEquals(0, data.content().readableBytes(), "HEAD 响应不得携带消息体数据");
        assertTrue(data.isEndStream(), "结束由 END_STREAM 表达");
        data.release();
    }

    @Test
    void getResponseStillWritesBodyOnSamePipeline() {
        EmbeddedChannel channel = pipeline("ok");

        channel.writeInbound(request(HttpMethod.GET, "/h2/get"));

        Http2HeadersFrame headers = assertInstanceOf(Http2HeadersFrame.class, channel.readOutbound());
        assertEquals("2", String.valueOf(headers.headers().get("content-length")),
                "GET 首部声明完整消息体长度");
        ByteBuf body = Unpooled.buffer();
        boolean endStream = false;
        Object out;
        while ((out = channel.readOutbound()) != null) {
            Http2DataFrame data = assertInstanceOf(Http2DataFrame.class, out);
            body.writeBytes(data.content());
            endStream = data.isEndStream();
            data.release();
        }
        assertEquals("ok", body.toString(StandardCharsets.UTF_8), "同一管线上 GET 照常写出消息体数据帧");
        assertTrue(endStream, "消息体以 END_STREAM 收尾");
        body.release();
    }

    @Test
    void headStreamResponseSkipsSubscriptionAndBody() {
        AtomicInteger subscriptions = new AtomicInteger();
        Flux<byte[]> stream = Flux.just("ok".getBytes(StandardCharsets.UTF_8))
                .doOnSubscribe(subscription -> subscriptions.incrementAndGet());
        EmbeddedChannel channel = pipeline(stream);

        channel.writeInbound(request(HttpMethod.HEAD, "/h2/stream"));

        List<Http2Frame> frames = readFrames(channel);
        assertEquals(2, frames.size(), "流式 HEAD 响应只写首部帧与结束帧");
        Http2HeadersFrame headers = assertInstanceOf(Http2HeadersFrame.class, frames.get(0));
        assertEquals("200", String.valueOf(headers.headers().get(":status")));
        assertNull(headers.headers().get("content-length"), "流式响应长度未知，HEAD 省略该头");
        assertNull(headers.headers().get("transfer-encoding"), "无体响应不带传输编码");
        Http2DataFrame data = assertInstanceOf(Http2DataFrame.class, frames.get(1));
        assertEquals(0, data.content().readableBytes(), "流式消息体不得写出");
        assertTrue(data.isEndStream());
        data.release();
        assertEquals(0, subscriptions.get(), "HEAD 响应不得订阅流式消息体");
    }
}