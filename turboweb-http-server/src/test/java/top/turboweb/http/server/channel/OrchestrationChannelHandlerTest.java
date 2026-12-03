package top.turboweb.http.server.channel;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;
import top.turboweb.http.connection.SequencedDataChunk;
import top.turboweb.http.connection.SequencedHttpConnection;
import top.turboweb.http.connection.SequencedRequest;
import top.turboweb.http.context.HttpContext;
import top.turboweb.http.middleware.Middleware;
import top.turboweb.http.orchestrator.ExceptionHandlerManager;
import top.turboweb.http.orchestrator.HttpCorsConfig;
import top.turboweb.http.orchestrator.RequestOrchestrator;
import top.turboweb.http.orchestrator.ResultToMessageHandler;
import top.turboweb.http.orchestrator.parser.HttpContentParserManager;
import top.turboweb.http.orchestrator.writer.ResponseMessageWriter;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.session.BackHoleSessionManager;
import top.turboweb.http.testkit.Stubs;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link top.turboweb.http.server.channel.OrchestrationChannelHandler} 的调度行为锚：
 * 只接收封章后的 {@link SequencedRequest}，以封装携带的序列号建立一请求一连接，
 * 编排原始请求并在返回后归还收到的请求引用；未封章的裸请求不经编排原样透传，
 * 由下游处理器决定。
 * <p>编排器为九组件齐备的真实实例，微任务执行器同步直跑使编排可断言。
 */
class OrchestrationChannelHandlerTest {

    /** 捕获编排上下文的中间件：编排是否发生与连接序列号都经上下文观察 */
    private static final class ContextCapturingMiddleware extends Middleware {

        private final List<HttpContext> contexts;

        private ContextCapturingMiddleware(List<HttpContext> contexts) {
            this.contexts = contexts;
        }

        @Override
        public Object invoke(HttpContext ctx) {
            contexts.add(ctx);
            return "ok";
        }
    }

    /** 空资源管理器：解析器管理器构造所需的只读资源视图，不登记任何资源 */
    private static ResourceProvider emptyResourceProvider() {
        return new ResourceManager.Builder().build(new LinkedHashMap<>());
    }

    /** 装配九组件齐备的真实编排器：同步微任务执行器、捕获上下文的中间件 */
    private static RequestOrchestrator orchestrator(List<HttpContext> contexts) {
        return RequestOrchestrator.builder()
                .middleware(new ContextCapturingMiddleware(contexts))
                .resourceManager(testResourceManager(Stubs.directExecutor()))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())
                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(new HttpContentParserManager(StandardCharsets.UTF_8, List.of(), emptyResourceProvider()))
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

    private static FullHttpRequest getRequest(String uri) {
        return new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    }

    /**
     * 读尽并清理出站：编排走新写出线后，结束标记为共享单例，
     * 不得经 finishAndReleaseAll 整体释放，只释放内容块。
     */
    private static void drainOutbound(EmbeddedChannel channel) {
        Object out;
        while ((out = channel.readOutbound()) != null) {
            if (out instanceof io.netty.handler.codec.http.LastHttpContent) {
                // 结束标记为共享单例，不释放
                continue;
            }
            if (out instanceof io.netty.handler.codec.http.HttpContent content) {
                content.release();
            }
        }
    }

    /**
     * 读出出站消息并解开序列化信使：编排写出经 {@link SequencedDataChunk} 承载原始出站消息。
     */
    private static Object readSequencedOutbound(EmbeddedChannel channel) {
        Object out = channel.readOutbound();
        return out instanceof SequencedDataChunk chunk ? chunk.message() : out;
    }

    @Test
    void sequencedRequestIsOrchestratedWithSequenceCarryingConnection() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                top.turboweb.http.server.channel.OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());
        FullHttpRequest request = getRequest("/a");
        assertEquals(1, request.refCnt());

        channel.writeInbound(new SequencedRequest(5, request));

        assertEquals(1, contexts.size(), "封章请求进入编排");
        SequencedHttpConnection connection = assertInstanceOf(SequencedHttpConnection.class,
                contexts.get(0).httpConnection());
        assertEquals(5, connection.sequence(), "连接携带封装分配的序列号");
        assertSame(channel, connection.getChannel());
        assertEquals(0, request.refCnt(), "调度器返回后归还收到的请求引用");
        drainOutbound(channel);
    }

    @Test
    void eachSequencedRequestGetsItsOwnConnection() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                top.turboweb.http.server.channel.OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());
        FullHttpRequest first = getRequest("/1");
        FullHttpRequest second = getRequest("/2");

        channel.writeInbound(new SequencedRequest(1, first));
        channel.writeInbound(new SequencedRequest(2, second));

        assertEquals(2, contexts.size(), "两个请求各自编排");
        SequencedHttpConnection firstConnection = assertInstanceOf(SequencedHttpConnection.class,
                contexts.get(0).httpConnection());
        SequencedHttpConnection secondConnection = assertInstanceOf(SequencedHttpConnection.class,
                contexts.get(1).httpConnection());
        assertTrue(firstConnection != secondConnection, "一请求一连接");
        assertEquals(1, firstConnection.sequence());
        assertEquals(2, secondConnection.sequence());
        drainOutbound(channel);
    }

    @Test
    void headRequestWritesHeadersOnly() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                top.turboweb.http.server.channel.OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.HEAD, "/head");

        channel.writeInbound(new SequencedRequest(1, request));

        assertEquals(1, contexts.size(), "HEAD 请求照常进入编排");
        HttpResponse response = assertInstanceOf(HttpResponse.class, readSequencedOutbound(channel));
        assertEquals("2", response.headers().get("Content-Length"), "Content-Length 取完整响应体长度");
        assertSame(LastHttpContent.EMPTY_LAST_CONTENT, readSequencedOutbound(channel), "首部后直接写结束标记");
        assertNull(readSequencedOutbound(channel), "HEAD 响应不得写出消息体");
        drainOutbound(channel);
    }

    @Test
    void rawRequestPassesThroughUnorchestrated() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                top.turboweb.http.server.channel.OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());
        FullHttpRequest upgrade = getRequest("/ws");
        upgrade.headers().set("Upgrade", "websocket");
        FullHttpRequest plain = getRequest("/a");

        // 升级协议握手与未封章请求都不经本处理器，原样透传交由下游决定
        channel.writeInbound(upgrade);
        channel.writeInbound(plain);

        assertSame(upgrade, channel.readInbound(), "升级协议请求原样透传");
        assertSame(plain, channel.readInbound(), "未封章请求原样透传");
        assertTrue(contexts.isEmpty(), "未封章请求不经编排");
        channel.finishAndReleaseAll();
    }
}
