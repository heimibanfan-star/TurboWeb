package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.testkit.Requests;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpContentParserManager} 的工厂路由与降级：命中工厂新建解析器、未命中降级空内容单例；
 * 以及构造期注册校验与资源注入口径。
 */
class HttpContentParserManagerTest {

    /** 空资源管理器：解析器管理器构造所需的只读资源视图，不登记任何资源。 */
    private static ResourceProvider provider() {
        return new ResourceManager.Builder().build(new LinkedHashMap<>());
    }

    private static HttpContentParserManager manager() {
        return new HttpContentParserManager(StandardCharsets.UTF_8, List.of(), provider());
    }

    private static FullHttpRequest xmlRequest(String contentType) {
        return Requests.raw(HttpMethod.POST, "/x", contentType, "<a/>", StandardCharsets.UTF_8);
    }

    /** 按请求收集分块的解析器测试桩：offer 内拷贝字节，parse 拼回字符串，实例独占请求态。 */
    private static final class CollectingParser implements HttpContentParser {
        private final ByteArrayOutputStream collected = new ByteArrayOutputStream();

        @Override
        public CompletableFuture<Void> offer(ByteBuf chunk) {
            byte[] copy = new byte[chunk.readableBytes()];
            chunk.getBytes(chunk.readerIndex(), copy);
            collected.writeBytes(copy);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Object> parse() {
            return CompletableFuture.completedFuture(collected.toString(StandardCharsets.UTF_8));
        }
    }

    /** 工厂测试桩：记录初始化次数、次序、资源提供者，以及每次创建收到的请求头与缺省字符集。 */
    private static class RecordingFactory implements HttpContentParserFactory {
        private final Set<ContentType> types;
        private final String name;
        private final List<String> order;
        ResourceProvider seenProvider;
        int initCount;
        int newParserCount;
        HttpRequest seenHead;
        Charset seenCharset;
        HttpContentParser lastParser;

        RecordingFactory(String mimeType, String name, List<String> order) {
            this.types = Set.of(ContentType.create(mimeType));
            this.name = name;
            this.order = order;
        }

        @Override
        public Set<ContentType> contentTypes() {
            return types;
        }

        @Override
        public void init(ResourceProvider resourceProvider) {
            this.seenProvider = resourceProvider;
            this.initCount++;
            order.add(name);
        }

        @Override
        public HttpContentParser newParser(HttpRequest head, Charset defaultCharset) {
            this.newParserCount++;
            this.seenHead = head;
            this.seenCharset = defaultCharset;
            this.lastParser = new CollectingParser();
            return this.lastParser;
        }
    }

    private static RecordingFactory xmlFactory() {
        return new RecordingFactory("application/xml", "xml", new ArrayList<>());
    }

    @Test
    void nullDefaultCharsetIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new HttpContentParserManager(null, List.of(), provider()));
        assertEquals("defaultCharset can not be null", ex.getMessage());
    }

    @Test
    void nullParserFactoriesIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, null, provider()));
        assertEquals("parserFactories can not be null", ex.getMessage());
    }

    @Test
    void nullResourceProviderIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, List.of(), null));
        assertEquals("resourceProvider can not be null", ex.getMessage());
    }

    @Test
    void nullRequestIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class, () -> manager().newParser(null));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void missingContentTypeFallsBackToVoidParser() {
        FullHttpRequest req = Requests.get("/x");
        try {
            assertSame(VoidContentParser.INSTANCE, manager().newParser(req), "无 Content-Type 头时降级空内容");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void unsupportedTypeFallsBackToVoidParser() {
        RecordingFactory factory = xmlFactory();
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(factory), provider());
        FullHttpRequest req = xmlRequest("text/plain; charset=UTF-8");
        try {
            assertSame(VoidContentParser.INSTANCE, manager.newParser(req), "无工厂承接的声明类型降级空内容");
            assertEquals(0, factory.newParserCount, "未命中的工厂不被调用");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void fallbackSharesOneVoidInstanceAcrossRequests() {
        HttpContentParserManager manager = manager();
        FullHttpRequest first = Requests.get("/a");
        FullHttpRequest second = xmlRequest("text/plain");
        try {
            assertSame(manager.newParser(first), manager.newParser(second),
                    "降级解析器无请求态，跨请求共用单例");
        } finally {
            Requests.release(first);
            Requests.release(second);
        }
    }

    @Test
    void declaredTypeRoutesToRegisteredFactory() {
        RecordingFactory factory = xmlFactory();
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(factory), provider());
        FullHttpRequest req = xmlRequest("application/xml");
        try {
            HttpContentParser parser = manager.newParser(req);
            assertSame(factory.lastParser, parser, "命中工厂的产出原样返回");
            assertEquals(1, factory.newParserCount);
            assertSame(req, factory.seenHead, "请求头原样透传给工厂");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void routingIgnoresCaseOnBothSides() {
        RecordingFactory factory = new RecordingFactory("Application/XML", "xml", new ArrayList<>());
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(factory), provider());
        FullHttpRequest req = xmlRequest("APPLICATION/XML");
        try {
            HttpContentParser parser = manager.newParser(req);
            assertSame(factory.lastParser, parser, "注册键与请求头均按转小写归一后匹配");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void charsetSegmentDoesNotParticipateInRouting() {
        RecordingFactory factory = xmlFactory();
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(factory), provider());
        FullHttpRequest req = xmlRequest("application/xml; charset=UTF-8");
        try {
            HttpContentParser parser = manager.newParser(req);
            assertSame(factory.lastParser, parser, "编码段不参与路由");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void factoryReceivesManagerDefaultCharset() {
        RecordingFactory factory = xmlFactory();
        HttpContentParserManager manager =
                new HttpContentParserManager(Charset.forName("GBK"), List.of(factory), provider());
        FullHttpRequest req = xmlRequest("application/xml");
        try {
            manager.newParser(req);
            assertEquals(Charset.forName("GBK"), factory.seenCharset, "装配期缺省字符集透传给命中的工厂");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void eachRequestGetsItsOwnParser() {
        RecordingFactory factory = xmlFactory();
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(factory), provider());
        FullHttpRequest first = xmlRequest("application/xml");
        FullHttpRequest second = xmlRequest("application/xml");
        try {
            HttpContentParser firstParser = manager.newParser(first);
            HttpContentParser secondParser = manager.newParser(second);

            assertNotSame(firstParser, secondParser, "解析器每请求新建，请求态不跨请求共享");
            assertEquals(2, factory.newParserCount, "每次请求都向工厂要一次解析器");

            ByteBuf firstChunk = Unpooled.wrappedBuffer("one".getBytes(StandardCharsets.UTF_8));
            ByteBuf secondChunk = Unpooled.wrappedBuffer("two".getBytes(StandardCharsets.UTF_8));
            try {
                firstParser.offer(firstChunk);
                secondParser.offer(secondChunk);
                assertEquals("one", firstParser.parse().join(), "先到的请求只收自己的分块");
                assertEquals("two", secondParser.parse().join(), "后到的请求不受前一请求残留影响");
            } finally {
                firstChunk.release();
                secondChunk.release();
            }
        } finally {
            Requests.release(first);
            Requests.release(second);
        }
    }

    @Test
    void duplicateFactoriesAreRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8,
                        List.of(new RecordingFactory("application/xml", "first", new ArrayList<>()),
                                new RecordingFactory("APPLICATION/XML", "second", new ArrayList<>())),
                        provider()));
        assertEquals("duplicate parser factory for content type application/xml", ex.getMessage());
    }

    @Test
    void initInjectsProviderIntoFactoriesInRegistrationOrder() {
        ResourceProvider resourceProvider = provider();
        List<String> order = new ArrayList<>();
        RecordingFactory first = new RecordingFactory("application/one", "first", order);
        RecordingFactory second = new RecordingFactory("application/two", "second", order);

        new HttpContentParserManager(StandardCharsets.UTF_8, List.of(first, second), resourceProvider);

        assertEquals(List.of("first", "second"), order, "工厂按传入顺序初始化");
        assertSame(resourceProvider, first.seenProvider, "工厂收到管理器构造时的资源提供者");
        assertSame(resourceProvider, second.seenProvider, "每个工厂收到同一资源提供者");
        assertEquals(1, first.initCount, "每个工厂恰初始化一次");
        assertEquals(1, second.initCount, "每个工厂恰初始化一次");
    }

    @Test
    void initFailureFailsConstruction() {
        RecordingFactory failing = new RecordingFactory("application/one", "failing", new ArrayList<>()) {
            @Override
            public void init(ResourceProvider resourceProvider) {
                super.init(resourceProvider);
                throw new IllegalStateException("init boom");
            }
        };

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, List.of(failing), provider()));

        assertEquals("init boom", ex.getMessage(), "工厂初始化异常原样传播，构造失败");
    }

    @Test
    void registrationFailureSkipsFactoryInitialization() {
        List<String> order = new ArrayList<>();
        RecordingFactory first = new RecordingFactory("application/xml", "first", order);
        RecordingFactory second = new RecordingFactory("application/xml", "second", order);

        assertThrows(IllegalArgumentException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, List.of(first, second), provider()));

        assertTrue(order.isEmpty(), "注册校验失败时不调用任何工厂的初始化");
        assertEquals(0, first.initCount, "先注册的工厂也未被初始化");
    }

    @Test
    void factoryCreationFailurePropagatesWithoutFallback() {
        HttpContentParserFactory failing = new HttpContentParserFactory() {
            @Override
            public Set<ContentType> contentTypes() {
                return Set.of(ContentType.create("application/xml"));
            }

            @Override
            public HttpContentParser newParser(HttpRequest head, Charset defaultCharset) {
                throw new IllegalStateException("newParser boom");
            }
        };
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(failing), provider());
        FullHttpRequest req = xmlRequest("application/xml");
        try {
            IllegalStateException ex = assertThrows(IllegalStateException.class, () -> manager.newParser(req));
            assertEquals("newParser boom", ex.getMessage(), "命中工厂后创建失败原样传播，不降级空内容");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void defaultInitIsNoOpAndFactoryStillRoutes() {
        // 未覆写 init 的工厂以接口默认空实现完成装配，路由与创建不受影响
        HttpContentParserFactory minimal = new HttpContentParserFactory() {
            @Override
            public Set<ContentType> contentTypes() {
                return Set.of(ContentType.create("application/xml"));
            }

            @Override
            public HttpContentParser newParser(HttpRequest head, Charset defaultCharset) {
                return new CollectingParser();
            }
        };
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(minimal), provider());
        FullHttpRequest req = xmlRequest("application/xml");
        try {
            HttpContentParser parser = manager.newParser(req);
            ByteBuf chunk = Unpooled.wrappedBuffer("<a/>".getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
                assertEquals("<a/>", parser.parse().join());
            } finally {
                chunk.release();
            }
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void voidFallbackProducesNoContent() {
        FullHttpRequest req = Requests.get("/x");
        try {
            HttpContentParser parser = manager().newParser(req);
            ByteBuf chunk = Unpooled.wrappedBuffer("ignored".getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
                assertNull(parser.parse().join(), "降级路径不产出内容");
                assertEquals(1, chunk.refCnt(), "降级路径不持有分块");
            } finally {
                chunk.release();
            }
        } finally {
            Requests.release(req);
        }
    }
}