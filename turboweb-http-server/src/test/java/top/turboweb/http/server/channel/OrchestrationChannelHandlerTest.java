package top.turboweb.http.server.channel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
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
import top.turboweb.http.core.ContentType;
import top.turboweb.http.middleware.Middleware;
import top.turboweb.http.orchestrator.ExceptionHandlerManager;
import top.turboweb.http.orchestrator.HttpCorsConfig;
import top.turboweb.http.orchestrator.RequestOrchestrator;
import top.turboweb.http.orchestrator.ResultToMessageHandler;
import top.turboweb.http.orchestrator.parser.v2.FormContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParser;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParserManager;
import top.turboweb.http.orchestrator.parser.v2.JsonContentParserFactory;
import top.turboweb.http.orchestrator.writer.ResponseMessageWriter;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.server.inbound.GateInboundHttpData;
import top.turboweb.http.session.BackHoleSessionManager;
import top.turboweb.http.testkit.Stubs;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link top.turboweb.http.server.channel.OrchestrationChannelHandler} 的调度行为锚：
 * 只接收封章后的 {@link SequencedRequest}，以封装携带的序列号建立一请求一连接，
 * 请求载体直接交编排器、请求体以分块热流在任务线程内消费；未封章的裸请求不经编排原样透传，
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

    /** 解析器资源视图：以内置空间登记同步卸载执行器，供内置解析器工厂按名取用 */
    private static ResourceProvider parserResourceProvider() {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, Stubs.directExecutor());
        return new ResourceManager.Builder().build(builtins);
    }

    /** 装配九组件齐备的真实编排器：同步微任务执行器、捕获上下文的中间件，内置表单与JSON工厂缺省注册 */
    private static RequestOrchestrator orchestrator(List<HttpContext> contexts) {
        return orchestrator(contexts, List.of(new FormContentParserFactory(), new JsonContentParserFactory()));
    }

    /** 装配九组件齐备的真实编排器：解析器工厂按入参登记，供观察逐块交付后的请求体 */
    private static RequestOrchestrator orchestrator(List<HttpContext> contexts, List<HttpContentParserFactory> factories) {
        return RequestOrchestrator.builder()
                .middleware(new ContextCapturingMiddleware(contexts))
                .resourceManager(testResourceManager(Stubs.directExecutor()))
                .responseMessageWriter(new ResponseMessageWriter(writerResourceManager(), List.of()))
                .resultToMessageHandler(new ResultToMessageHandler(new JacksonJsonSerializer()))
                .corsConfig(HttpCorsConfig.builder().build())
                .exceptionHandlerManager(new ExceptionHandlerManager(Set.of()))
                .sessionManagerHolder(() -> new BackHoleSessionManager())
                .defaultCharset(StandardCharsets.UTF_8)
                .contentParserManager(new HttpContentParserManager(StandardCharsets.UTF_8, factories, parserResourceProvider()))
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

    /** 无体请求载体：请求体已收齐（等价于门处理器收到终止块），订阅即正常结束 */
    private static GateInboundHttpData getRequest(String uri) {
        return getRequest(HttpMethod.GET, uri);
    }

    private static GateInboundHttpData getRequest(HttpMethod method, String uri) {
        GateInboundHttpData carrier = new GateInboundHttpData(
                new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, uri),
                () -> {
                }, () -> {
                });
        carrier.complete();
        return carrier;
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
        GateInboundHttpData request = getRequest("/a");

        channel.writeInbound(new SequencedRequest(5, request));

        assertEquals(1, contexts.size(), "封章请求进入编排");
        SequencedHttpConnection connection = assertInstanceOf(SequencedHttpConnection.class,
                contexts.get(0).httpConnection());
        assertEquals(5, connection.sequence(), "连接携带封装分配的序列号");
        assertSame(channel, connection.getChannel());
        drainOutbound(channel);
    }

    @Test
    void eachSequencedRequestGetsItsOwnConnection() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                top.turboweb.http.server.channel.OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());
        GateInboundHttpData first = getRequest("/1");
        GateInboundHttpData second = getRequest("/2");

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
        GateInboundHttpData request = getRequest(HttpMethod.HEAD, "/head");

        channel.writeInbound(new SequencedRequest(1, request));

        assertEquals(1, contexts.size(), "HEAD 请求照常进入编排");
        HttpResponse response = assertInstanceOf(HttpResponse.class, readSequencedOutbound(channel));
        assertEquals("2", response.headers().get("Content-Length"), "Content-Length 取完整响应体长度");
        assertSame(LastHttpContent.EMPTY_LAST_CONTENT, readSequencedOutbound(channel), "首部后直接写结束标记");
        assertNull(readSequencedOutbound(channel), "HEAD 响应不得写出消息体");
        drainOutbound(channel);
    }

    @Test
    void carrierBodyChunksAreConsumedInParserAndReferencesReturned() {
        List<HttpContext> contexts = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        // 自定义解析器在每次消化调用内拷贝分块字节，收口时拼接，证实分块经流逐块交付而非随整块请求给出
        HttpContentParserFactory capturing = new HttpContentParserFactory() {
            @Override
            public Set<ContentType> contentTypes() {
                return Set.of(ContentType.create("text/plain"));
            }

            @Override
            public HttpContentParser newParser(HttpRequest head, Charset defaultCharset) {
                return new HttpContentParser() {
                    private final ByteArrayOutputStream collected = new ByteArrayOutputStream();

                    @Override
                    public CompletableFuture<Void> offer(ByteBuf chunk) {
                        byte[] bytes = new byte[chunk.readableBytes()];
                        chunk.readBytes(bytes);
                        collected.writeBytes(bytes);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public CompletableFuture<Object> parse() {
                        bodies.add(collected.toString(StandardCharsets.UTF_8));
                        return CompletableFuture.completedFuture("parsed");
                    }
                };
            }
        };
        EmbeddedChannel channel = new EmbeddedChannel(
                OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts, List.of(capturing))).build());

        DefaultFullHttpRequest head = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/body");
        head.headers().set("Content-Type", "text/plain");
        GateInboundHttpData carrier = new GateInboundHttpData(head, () -> {
        }, () -> {
        });
        ByteBuf first = Unpooled.buffer().writeBytes("hel".getBytes(StandardCharsets.UTF_8));
        ByteBuf second = Unpooled.buffer().writeBytes("lo".getBytes(StandardCharsets.UTF_8));
        carrier.enqueue(first);
        carrier.enqueue(second);
        carrier.complete();

        channel.writeInbound(new SequencedRequest(1, carrier));

        assertEquals(List.of("hello"), bodies, "订阅前入队的分块经喂入桥逐块交付，收齐后拼为完整请求体");
        assertEquals(1, contexts.size(), "载体直接进入编排，不等请求体收齐");
        assertEquals(0, head.refCnt(), "编排后释放随载体转移的请求头引用");
        assertEquals(0, first.refCnt(), "分块交付完毕即由载体归还引用");
        assertEquals(0, second.refCnt());
        drainOutbound(channel);
    }

    @Test
    void unmatchedContentTypeBodyIsTerminatedAtOrchestrationEnd() {
        List<HttpContext> contexts = new ArrayList<>();
        // 类型未命中降级空内容：不订阅请求体，未收齐也未取尽的分块归编排收尾兜底
        EmbeddedChannel channel = new EmbeddedChannel(
                OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts, List.of())).build());

        DefaultFullHttpRequest head = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/body");
        head.headers().set("Content-Type", "text/plain");
        GateInboundHttpData carrier = new GateInboundHttpData(head, () -> {
        }, () -> {
        });
        ByteBuf first = Unpooled.buffer().writeBytes("hel".getBytes(StandardCharsets.UTF_8));
        carrier.enqueue(first);

        channel.writeInbound(new SequencedRequest(1, carrier));

        assertEquals(1, contexts.size(), "请求体未取尽不妨碍编排完成");
        assertNull(contexts.get(0).message().content(), "类型未命中以无内容形态进入中间件链");
        assertEquals(0, first.refCnt(), "未消费分块由收尾终止就地释放");
        assertEquals(0, head.refCnt(), "编排收尾归还随载体转移的请求头引用");
        assertTrue(carrier.isTerminated(), "编排收尾无条件终止请求体流");
        ByteBuf late = Unpooled.buffer().writeBytes("lo".getBytes(StandardCharsets.UTF_8));
        carrier.enqueue(late);
        assertEquals(0, late.refCnt(), "请求体流已终止，迟到分块入队即被就地释放");
        drainOutbound(channel);
    }

    @Test
    void abortedBodyFailsParseAndReturnsReferences() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());

        DefaultFullHttpRequest head = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/body");
        head.headers().set("Content-Type", "application/json");
        GateInboundHttpData carrier = new GateInboundHttpData(head, () -> {
        }, () -> {
        });
        ByteBuf first = Unpooled.buffer().writeBytes("{\"a\"".getBytes(StandardCharsets.UTF_8));
        ByteBuf second = Unpooled.buffer().writeBytes(":1}".getBytes(StandardCharsets.UTF_8));
        carrier.enqueue(first);
        carrier.enqueue(second);
        // 连接中断使请求体异常终止：尚未交付的分块引用须一并归还，不得随错误信号丢弃
        carrier.abort(new IllegalStateException("connection is closed"));

        channel.writeInbound(new SequencedRequest(1, carrier));

        assertTrue(contexts.isEmpty(), "请求体异常终止使解析抛出，中间件链不进入");
        HttpResponse response = assertInstanceOf(HttpResponse.class, readSequencedOutbound(channel));
        assertEquals(500, response.status().code(), "解析异常落兜底页");
        assertEquals(0, head.refCnt(), "异常终止后编排收尾仍归还随载体转移的请求头引用");
        assertEquals(0, first.refCnt(), "异常终止时归还尚未交付分块的引用");
        assertEquals(0, second.refCnt());
        drainOutbound(channel);
    }

    @Test
    void rawRequestPassesThroughUnorchestrated() {
        List<HttpContext> contexts = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(
                top.turboweb.http.server.channel.OrchestrationChannelHandler.builder().orchestrator(orchestrator(contexts)).build());
        GateInboundHttpData upgrade = new GateInboundHttpData(
                new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ws") {{
                    headers().set("Upgrade", "websocket");
                }},
                () -> {
                }, () -> {
                });
        GateInboundHttpData plain = getRequest("/a");

        // 升级协议握手与未封章请求都不经本处理器，原样透传交由下游决定
        channel.writeInbound(upgrade);
        channel.writeInbound(plain);

        assertSame(upgrade, channel.readInbound(), "升级协议请求原样透传");
        assertSame(plain, channel.readInbound(), "未封章请求原样透传");
        assertTrue(contexts.isEmpty(), "未封章请求不经编排");
        channel.finishAndReleaseAll();
    }
}
