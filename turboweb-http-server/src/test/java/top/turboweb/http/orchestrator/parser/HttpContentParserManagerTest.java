package top.turboweb.http.orchestrator.parser;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import top.turboweb.http.core.MultipartFile;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.testkit.Carriers;
import top.turboweb.http.testkit.Requests;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpContentParserManager} 的内容类型路由：内置解析器优先、自定义解析器次之、
 * 无匹配回落 {@code null}；以及构造期注册校验口径。
 */
class HttpContentParserManagerTest {

    /** multipart 夹具：一个普通字段 k 与一个文件字段 doc（与表单内容用例同形）。 */
    private static final String MULTIPART_BODY =
            "--T\r\nContent-Disposition: form-data; name=\"k\"\r\n\r\nv\r\n"
                    + "--T\r\nContent-Disposition: form-data; name=\"doc\"; filename=\"a.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\nhello\r\n--T--\r\n";

    private static FullHttpRequest multipart() {
        return Requests.raw(HttpMethod.POST, "/up", "multipart/form-data; boundary=T",
                MULTIPART_BODY, StandardCharsets.UTF_8);
    }

    /** 空资源管理器：解析器管理器构造所需的只读资源视图，不登记任何资源。 */
    private static ResourceProvider provider() {
        return new ResourceManager.Builder().build(new LinkedHashMap<>());
    }

    private static HttpContentParserManager manager() {
        return new HttpContentParserManager(StandardCharsets.UTF_8, List.of(), provider());
    }

    /** 自定义解析器测试桩：记录收到的缺省字符集与资源提供者，返回标记内容以证实路由落点。 */
    private static final class MarkerParser implements HttpContentParser {
        private final Set<ContentType> types;
        private Charset seenCharset;
        private ResourceProvider seenProvider;

        MarkerParser(String mimeType) {
            this.types = Set.of(ContentType.create(mimeType));
        }

        @Override
        public Set<ContentType> contentTypes() {
            return types;
        }

        @Override
        public void init(ResourceProvider resourceProvider) {
            this.seenProvider = resourceProvider;
        }

        @Override
        public Object parse(HttpRequest head, Flux<ByteBuf> body, Charset defaultCharset) {
            this.seenCharset = defaultCharset;
            return new MarkerContent();
        }
    }

    private static final class MarkerContent {
    }

    @Test
    void nullDefaultCharsetIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new HttpContentParserManager(null, List.of(), provider()));
        assertEquals("defaultCharset can not be null", ex.getMessage());
    }

    @Test
    void nullCustomParsersIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, null, provider()));
        assertEquals("customParsers can not be null", ex.getMessage());
    }

    @Test
    void nullResourceProviderIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, List.of(), null));
        assertEquals("resourceProvider can not be null", ex.getMessage());
    }

    @Test
    void nullRequestIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> manager().parse(null, Flux.empty()));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void nullBodyIsRejected() {
        FullHttpRequest req = Requests.postJson("/x", "{}");
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> manager().parse(req, null));
            assertEquals("body can not be null", ex.getMessage());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void urlencodedRequestRoutesToFormContent() {
        FullHttpRequest req = Requests.postForm("/x", "name=alice&tag=a&tag=b");
        try {
            Object content = manager().parse(req, Carriers.bodyOf(req));
            FormRequestMessage.FormData form = assertInstanceOf(FormRequestMessage.FormData.class, content);
            assertEquals(List.of("alice"), form.formParams().get("name"));
            assertEquals(List.of("a", "b"), form.formParams().get("tag"));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void multipartRequestRoutesToFormContent() {
        FullHttpRequest req = multipart();
        try {
            Object content = manager().parse(req, Carriers.bodyOf(req));
            FormRequestMessage.MultipartFormData form =
                    assertInstanceOf(FormRequestMessage.MultipartFormData.class, content);
            List<MultipartFile> docs = form.formFiles().get("doc");
            assertEquals(1, docs.size(), "multipart 与 urlencoded 同由表单解析器承接");
            form.close();
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void jsonRequestRoutesToJsonContent() {
        FullHttpRequest req = Requests.postJson("/x", "{\"a\":1}");
        try {
            Object content = manager().parse(req, Carriers.bodyOf(req));
            String json = assertInstanceOf(String.class, content);
            assertEquals("{\"a\":1}", json);
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void builtinContentsAreTheChannelTypes() {
        FullHttpRequest formReq = Requests.postForm("/x", "k=v");
        FullHttpRequest multipartReq = multipart();
        FullHttpRequest jsonReq = Requests.postJson("/x", "{}");
        try {
            assertInstanceOf(FormRequestMessage.FormData.class,
                    manager().parse(formReq, Carriers.bodyOf(formReq)),
                    "表单渠道就是内置表单内容类，取数方按具体类认领");
            FormRequestMessage.MultipartFormData multipart = assertInstanceOf(
                    FormRequestMessage.MultipartFormData.class,
                    manager().parse(multipartReq, Carriers.bodyOf(multipartReq)));
            assertInstanceOf(AutoCloseable.class, multipart,
                    "持有解码器的多部分表单内容实现 AutoCloseable 进入统一关闭通道");
            multipart.close();
            assertInstanceOf(String.class, manager().parse(jsonReq, Carriers.bodyOf(jsonReq)),
                    "JSON 渠道产出内置解析器解析的字符串");
        } finally {
            Requests.release(formReq);
            Requests.release(multipartReq);
            Requests.release(jsonReq);
        }
    }

    @Test
    void jsonDecodedWithManagerDefaultCharsetWhenHeaderOmitsIt() {
        // 头不带 charset 段：体字节按 GBK 写入，管理器缺省字符集给 GBK，解析须按缺省解码
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "application/json",
                "{\"n\":\"张三\"}", Charset.forName("GBK"));
        try {
            HttpContentParserManager gbkManager =
                    new HttpContentParserManager(Charset.forName("GBK"), List.of(), provider());
            assertEquals("{\"n\":\"张三\"}",
                    assertInstanceOf(String.class, gbkManager.parse(req, Carriers.bodyOf(req))));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void unsupportedDeclaredTypeFallsBackToNull() {
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "text/plain; charset=UTF-8",
                "hello", StandardCharsets.UTF_8);
        try {
            assertNull(manager().parse(req, Carriers.bodyOf(req)), "无匹配解析器的声明类型回落 null，编码段不参与路由");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void missingContentTypeFallsBackToNull() {
        FullHttpRequest req = Requests.get("/x");
        try {
            assertNull(manager().parse(req, Carriers.bodyOf(req)), "无 Content-Type 头时回落 null");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void builtinMatchingIgnoresCase() {
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "APPLICATION/JSON",
                "{\"a\":1}", StandardCharsets.UTF_8);
        try {
            assertInstanceOf(String.class, manager().parse(req, Carriers.bodyOf(req)));
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void customParserRoutesByNormalizedType() {
        MarkerParser parser = new MarkerParser("Application/XML");
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(parser), provider());
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "APPLICATION/XML",
                "<a/>", StandardCharsets.UTF_8);
        try {
            assertInstanceOf(MarkerContent.class, manager.parse(req, Carriers.bodyOf(req)),
                    "注册键与请求头均按转小写归一后匹配");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void customParserReceivesManagerDefaultCharset() {
        MarkerParser parser = new MarkerParser("application/xml");
        ResourceProvider resourceProvider = provider();
        HttpContentParserManager manager =
                new HttpContentParserManager(Charset.forName("GBK"), List.of(parser), resourceProvider);
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "application/xml",
                "<a/>", StandardCharsets.UTF_8);
        try {
            manager.parse(req, Carriers.bodyOf(req));
            assertEquals(Charset.forName("GBK"), parser.seenCharset,
                    "管理器把装配期缺省字符集透传给自定义解析器");
            assertSame(resourceProvider, parser.seenProvider,
                    "管理器把构造期资源提供者注入自定义解析器");
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void customParserConflictingWithBuiltinIsRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8,
                        List.of(new MarkerParser("application/json")), provider()));
        assertEquals("custom parser content type application/json conflicts with builtin parser",
                ex.getMessage());
    }

    @Test
    void duplicateCustomParsersAreRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8,
                        List.of(new MarkerParser("application/xml"), new MarkerParser("APPLICATION/XML")), provider()));
        assertEquals("duplicate custom parser for content type application/xml", ex.getMessage());
    }

    /** 记录初始化次数、收到的资源提供者与跨解析器的初始化次序。 */
    private static class InitRecordingParser implements HttpContentParser {
        private final Set<ContentType> types;
        private final String name;
        private final List<String> order;
        private ResourceProvider seenProvider;
        private int initCount;

        InitRecordingParser(String mimeType, String name, List<String> order) {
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
        public Object parse(HttpRequest head, Flux<ByteBuf> body, Charset defaultCharset) {
            return new MarkerContent();
        }
    }

    @Test
    void initInjectsProviderIntoCustomParsersInRegistrationOrder() {
        ResourceProvider resourceProvider = provider();
        List<String> order = new ArrayList<>();
        InitRecordingParser first = new InitRecordingParser("application/one", "first", order);
        InitRecordingParser second = new InitRecordingParser("application/two", "second", order);

        new HttpContentParserManager(StandardCharsets.UTF_8, List.of(first, second), resourceProvider);

        assertEquals(List.of("first", "second"), order, "自定义解析器按传入顺序初始化");
        assertSame(resourceProvider, first.seenProvider, "解析器收到管理器构造时的资源提供者");
        assertSame(resourceProvider, second.seenProvider, "每个解析器收到同一资源提供者");
        assertEquals(1, first.initCount, "每个解析器恰初始化一次");
        assertEquals(1, second.initCount, "每个解析器恰初始化一次");
    }

    @Test
    void initFailureFailsConstruction() {
        InitRecordingParser failing = new InitRecordingParser("application/one", "failing", new ArrayList<>()) {
            @Override
            public void init(ResourceProvider resourceProvider) {
                super.init(resourceProvider);
                throw new IllegalStateException("init boom");
            }
        };

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, List.of(failing), provider()));

        assertEquals("init boom", ex.getMessage(), "解析器初始化异常原样传播，构造失败");
    }

    @Test
    void registrationFailureSkipsParserInitialization() {
        List<String> order = new ArrayList<>();
        InitRecordingParser conflicting = new InitRecordingParser("application/json", "conflicting", order);

        assertThrows(IllegalArgumentException.class,
                () -> new HttpContentParserManager(StandardCharsets.UTF_8, List.of(conflicting), provider()));

        assertTrue(order.isEmpty(), "注册校验失败时不调用任何解析器的初始化");
        assertEquals(0, conflicting.initCount, "冲突解析器未被初始化");
    }

    @Test
    void invalidJsonBodyPropagatesParseException() {
        FullHttpRequest req = Requests.postJson("/x", "not-a-json");
        try {
            RequestParseException ex = assertThrows(RequestParseException.class, () -> manager().parse(req, Carriers.bodyOf(req)));
            assertEquals("The request body is not a valid json", ex.getMessage());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void customParserFailurePropagatesWithoutFallback() {
        // 命中自定义解析器后其解析异常原样传播，不回落 null 兜底
        HttpContentParser failing = new HttpContentParser() {
            @Override
            public Set<ContentType> contentTypes() {
                return Set.of(ContentType.create("application/xml"));
            }

            @Override
            public Object parse(HttpRequest head, Flux<ByteBuf> body, Charset defaultCharset) {
                throw new RequestParseException("custom boom", StatusLine.BAD_REQUEST);
            }
        };
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(failing), provider());
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "application/xml",
                "<a/>", StandardCharsets.UTF_8);
        try {
            RequestParseException ex = assertThrows(RequestParseException.class, () -> manager.parse(req, Carriers.bodyOf(req)));
            assertEquals("custom boom", ex.getMessage());
            assertEquals(StatusLine.BAD_REQUEST, ex.getStatus());
        } finally {
            Requests.release(req);
        }
    }

    @Test
    void defaultInitIsNoOpAndParserStillRoutes() {
        // 未覆写 init 的解析器以接口默认空实现完成装配，路由与解析不受影响
        HttpContentParser minimal = new HttpContentParser() {
            @Override
            public Set<ContentType> contentTypes() {
                return Set.of(ContentType.create("application/xml"));
            }

            @Override
            public Object parse(HttpRequest head, Flux<ByteBuf> body, Charset defaultCharset) {
                return new MarkerContent();
            }
        };
        HttpContentParserManager manager =
                new HttpContentParserManager(StandardCharsets.UTF_8, List.of(minimal), provider());
        FullHttpRequest req = Requests.raw(HttpMethod.POST, "/x", "application/xml",
                "<a/>", StandardCharsets.UTF_8);
        try {
            assertInstanceOf(MarkerContent.class, manager.parse(req, Carriers.bodyOf(req)));
        } finally {
            Requests.release(req);
        }
    }

}
