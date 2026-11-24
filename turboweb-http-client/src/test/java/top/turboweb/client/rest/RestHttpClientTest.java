package top.turboweb.client.rest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.core.HttpClientEngine;
import top.turboweb.client.core.ReactiveClientConfig;
import top.turboweb.client.core.ReactiveHttpClientEngine;
import top.turboweb.client.core.StreamHandle;
import top.turboweb.client.core.StreamHandler;
import top.turboweb.client.rest.assembler.AbstractRequestAssembler;
import top.turboweb.client.rest.assembler.FormContentRequestAssembler;
import top.turboweb.client.rest.assembler.JsonContentRequestAssembler;
import top.turboweb.client.rest.assembler.NoContentRequestAssembler;
import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.client.rest.options.FormRequestOptions;
import top.turboweb.client.rest.options.JsonRequestOptions;
import top.turboweb.client.rest.options.RequestOptions;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.RequestLine;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.serializer.JsonSerializer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RestHttpClient 的语义与边界用例：以伪造引擎钉住请求装配口径，
 * 以本机 HTTP 对端做端到端验证。
 */
class RestHttpClientTest {

    /**
     * 捕获引擎：记录最近一次收到的请求消息，返回固定响应，不发起真实传输。
     */
    private static final class CapturingEngine implements HttpClientEngine {

        ByteRequestMessage lastRequest;

        @Override
        public ByteResponseMessage request(ByteRequestMessage request) {
            this.lastRequest = request;
            return new ByteResponseMessage(StatusLine.OK, "fake-body".getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public StreamHandle stream(ByteRequestMessage request, StreamHandler handler) {
            throw new UnsupportedOperationException("捕获引擎不支持流式请求");
        }

        @Override
        public void close() {
        }
    }

    /**
     * 无对应装配器的自定义请求选项：用于钉住择取失败时的拒绝语义。
     */
    private static final class UnregisteredOptions extends AbstractRequestOptions<UnregisteredOptions> {
    }

    /**
     * 标准选项的子类：用于钉住择取只按运行时类精确匹配，不沿父类链路回落。
     */
    private static final class CustomJsonOptions extends JsonRequestOptions {

        CustomJsonOptions(Object body) {
            super(body);
        }
    }

    /**
     * 固定请求体的自定义装配器：关注指定选项类型，产出固定文本的请求体，供钉住自定义登记生效。
     */
    private static final class FixedBodyAssembler<O extends AbstractRequestOptions<?>>
            extends AbstractRequestAssembler<O> {

        private final Class<O> optionsClass;
        private final String body;

        FixedBodyAssembler(Class<O> optionsClass, String body) {
            this.optionsClass = optionsClass;
            this.body = body;
        }

        @Override
        protected ByteRequestMessage doAssemble(RequestTarget requestTarget, HttpRequestMethod method,
                                                O options, JsonSerializer jsonSerializer) {
            return new ByteRequestMessage(new RequestLine(method, requestTarget),
                    body.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public Class<O> focusedOptionsClass() {
            return optionsClass;
        }
    }

    @AfterEach
    void tearDown() {
        for (AutoCloseable resource : closeables) {
            try {
                resource.close();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("资源关闭失败", e);
            }
        }
        closeables.clear();
    }

    private final List<AutoCloseable> closeables = new ArrayList<>();

    /**
     * 建立随用例关闭的传输引擎。
     */
    private ReactiveHttpClientEngine newEngine() {
        ReactiveHttpClientEngine engine = ReactiveHttpClientEngine.builder()
                .config(ReactiveClientConfig.builder().build())
                .build();
        closeables.add(engine);
        return engine;
    }

    /**
     * 建立随用例关闭的本机 HTTP 对端。
     */
    private HttpServer newServer(Map<String, String> seen) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/echo", exchange -> {
            try {
                String lengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
                byte[] body = lengthHeader != null && Integer.parseInt(lengthHeader) > 0
                        ? exchange.getRequestBody().readAllBytes()
                        : new byte[0];
                seen.put("method", exchange.getRequestMethod());
                seen.put("content-type", exchange.getRequestHeaders().getFirst("Content-Type"));
                seen.put("body", new String(body, StandardCharsets.UTF_8));
                byte[] resp = "echo-ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            } catch (Throwable t) {
                seen.put("handler-error", String.valueOf(t));
            }
        });
        server.start();
        closeables.add(() -> server.stop(0));
        return server;
    }

    @Test
    @DisplayName("通用三参入口按请求方式与选项装配请求")
    void requestBuildsMethodAndTargetFromOptions() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.request("http://example.com/api", HttpRequestMethod.OPTIONS, new RequestOptions());

        assertNotNull(engine.lastRequest);
        assertEquals(HttpRequestMethod.OPTIONS, engine.lastRequest.method());
        assertEquals("http://example.com/api", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("通用入口不带选项重载以默认选项发送空体")
    void requestWithoutOptionsUsesDefaultOptions() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.request("http://example.com/api", HttpRequestMethod.POST);

        assertNotNull(engine.lastRequest);
        assertEquals(HttpRequestMethod.POST, engine.lastRequest.method());
        assertEquals(0, engine.lastRequest.content().length);
        assertFalse(engine.lastRequest.headers().contains("Content-Type"));
    }

    @Test
    @DisplayName("默认选项发空体且不带 Content-Type")
    void defaultOptionsSendEmptyBodyWithoutContentType() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.post("http://example.com/api");

        assertNotNull(engine.lastRequest);
        assertEquals(0, engine.lastRequest.content().length);
        assertFalse(engine.lastRequest.headers().contains("Content-Type"));
    }

    @Test
    @DisplayName("JSON 选项经序列化器转文本并按选项字符集写入 Content-Type")
    void jsonOptionsSerializedWithCharsetContentType() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.post("http://example.com/api", new JsonRequestOptions(Map.of("name", "turbo")));

        assertNotNull(engine.lastRequest);
        assertEquals("application/json; charset=UTF-8", engine.lastRequest.headers().get("Content-Type"));
        assertTrue(new String(engine.lastRequest.content(), StandardCharsets.UTF_8).contains("\"name\":\"turbo\""));
    }

    @Test
    @DisplayName("JSON 选项自定义字符集时请求体与 Content-Type 同源联动")
    void jsonOptionsCustomCharsetDrivesBodyAndContentType() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.post("http://example.com/api",
                new JsonRequestOptions(Map.of("name", "turbo")).charset(StandardCharsets.UTF_16));

        assertNotNull(engine.lastRequest);
        assertEquals("application/json; charset=UTF-16", engine.lastRequest.headers().get("Content-Type"));
        assertTrue(new String(engine.lastRequest.content(), StandardCharsets.UTF_16).contains("\"name\":\"turbo\""));
    }

    @Test
    @DisplayName("表单选项按 urlencoded 编码并随体写入 Content-Type")
    void formOptionsEncodedAsUrlEncoded() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.post("http://example.com/api", new FormRequestOptions().text("name", "turbo"));

        assertNotNull(engine.lastRequest);
        assertEquals("application/x-www-form-urlencoded; charset=UTF-8",
                engine.lastRequest.headers().get("Content-Type"));
        assertEquals("name=turbo", new String(engine.lastRequest.content(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("选项查询参数与请求头并入请求消息")
    void optionsQueryParamsAndHeadersMergedIntoRequest() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.get("http://example.com/api",
                new RequestOptions().queryParam("page", "2").header("X-A", "1"));

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api?page=2", engine.lastRequest.requestLine().target().raw());
        assertEquals("1", engine.lastRequest.headers().get("X-A"));
        assertEquals(0, engine.lastRequest.content().length);
    }

    @Test
    @DisplayName("五族方法重载各装配对应请求方式")
    void methodOverloadsRouteToRightMethod() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();
        String url = "http://example.com/api";

        client.get(url);
        assertEquals(HttpRequestMethod.GET, engine.lastRequest.method());
        client.get(url, new RequestOptions());
        assertEquals(HttpRequestMethod.GET, engine.lastRequest.method());
        client.post(url);
        assertEquals(HttpRequestMethod.POST, engine.lastRequest.method());
        client.post(url, new JsonRequestOptions("body"));
        assertEquals(HttpRequestMethod.POST, engine.lastRequest.method());
        client.put(url);
        assertEquals(HttpRequestMethod.PUT, engine.lastRequest.method());
        client.put(url, new RequestOptions());
        assertEquals(HttpRequestMethod.PUT, engine.lastRequest.method());
        client.delete(url);
        assertEquals(HttpRequestMethod.DELETE, engine.lastRequest.method());
        client.delete(url, new FormRequestOptions().text("a", "b"));
        assertEquals(HttpRequestMethod.DELETE, engine.lastRequest.method());
        client.patch(url);
        assertEquals(HttpRequestMethod.PATCH, engine.lastRequest.method());
        client.patch(url, new RequestOptions());
        assertEquals(HttpRequestMethod.PATCH, engine.lastRequest.method());
    }

    @Test
    @DisplayName("发送侧对全部选项类型统一产出字节请求消息")
    void sendsUniformByteRequestMessage() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.get("http://example.com/api");
        assertNotNull(engine.lastRequest);
        assertInstanceOf(ByteRequestMessage.class, engine.lastRequest);

        client.post("http://example.com/api", new JsonRequestOptions(Map.of("name", "turbo")));
        assertInstanceOf(ByteRequestMessage.class, engine.lastRequest);

        client.post("http://example.com/api", new FormRequestOptions().text("a", "b"));
        assertInstanceOf(ByteRequestMessage.class, engine.lastRequest);
    }

    @Test
    @DisplayName("标准选项的子类不沿父类链路回落，未精确登记时拒绝")
    void standardOptionsSubclassWithoutRegistrationRejected() {
        RestHttpClient client = RestHttpClient.builder().engine(new CapturingEngine()).build();

        assertThrows(IllegalArgumentException.class,
                () -> client.post("http://example.com/api", new CustomJsonOptions(Map.of("name", "turbo"))));
    }

    @Test
    @DisplayName("无对应装配器的选项类型拒绝")
    void unregisteredOptionsTypeRejected() {
        RestHttpClient client = RestHttpClient.builder().engine(new CapturingEngine()).build();

        assertThrows(IllegalArgumentException.class,
                () -> client.post("http://example.com/api", new UnregisteredOptions()));
    }

    @Test
    @DisplayName("自定义装配器承载未登记装配器的选项类型")
    void customAssemblerServesUnregisteredOptionsType() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder()
                .engine(engine)
                .assembler(UnregisteredOptions.class, new FixedBodyAssembler<>(UnregisteredOptions.class, "custom-body"))
                .build();

        client.post("http://example.com/api", new UnregisteredOptions().queryParam("page", "2"));

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api?page=2", engine.lastRequest.requestLine().target().raw());
        assertEquals("custom-body", new String(engine.lastRequest.content(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("登记内置已含的选项类型时拒绝")
    void customAssemblerConflictingWithBuiltInRejected() {
        assertThrows(IllegalArgumentException.class, () -> RestHttpClient.builder()
                .assembler(RequestOptions.class, new NoContentRequestAssembler()));
        assertThrows(IllegalArgumentException.class, () -> RestHttpClient.builder()
                .assembler(FormRequestOptions.class, new FormContentRequestAssembler()));
        assertThrows(IllegalArgumentException.class, () -> RestHttpClient.builder()
                .assembler(JsonRequestOptions.class, new JsonContentRequestAssembler()));
    }

    @Test
    @DisplayName("内置选项的子类可登记自定义装配器且对该子类生效")
    void customAssemblerOnBuiltInSubclassTakesEffect() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder()
                .engine(engine)
                .assembler(CustomJsonOptions.class, new FixedBodyAssembler<>(CustomJsonOptions.class, "json-override"))
                .build();

        client.post("http://example.com/api", new CustomJsonOptions(Map.of("name", "turbo")));

        assertNotNull(engine.lastRequest);
        assertEquals("json-override", new String(engine.lastRequest.content(), StandardCharsets.UTF_8));
        assertFalse(engine.lastRequest.headers().contains("Content-Type"));
    }

    @Test
    @DisplayName("同一选项类型重复登记自定义装配器以最后一次为准")
    void repeatedCustomAssemblerRegistrationLastWins() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder()
                .engine(engine)
                .assembler(UnregisteredOptions.class, new FixedBodyAssembler<>(UnregisteredOptions.class, "first"))
                .assembler(UnregisteredOptions.class, new FixedBodyAssembler<>(UnregisteredOptions.class, "second"))
                .build();

        client.post("http://example.com/api", new UnregisteredOptions());

        assertNotNull(engine.lastRequest);
        assertEquals("second", new String(engine.lastRequest.content(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("自定义装配器仅对登记的客户端生效")
    void customAssemblerIsolatedToItsClient() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient custom = RestHttpClient.builder()
                .engine(engine)
                .assembler(UnregisteredOptions.class, new FixedBodyAssembler<>(UnregisteredOptions.class, "custom-body"))
                .build();
        RestHttpClient plain = RestHttpClient.builder().engine(new CapturingEngine()).build();

        custom.post("http://example.com/api", new UnregisteredOptions());

        assertNotNull(engine.lastRequest);
        assertEquals("custom-body", new String(engine.lastRequest.content(), StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class,
                () -> plain.post("http://example.com/api", new UnregisteredOptions()));
    }

    @Test
    @DisplayName("登记自定义装配器时参数为 null 拒绝")
    void nullCustomAssemblerArgumentsRejected() {
        assertThrows(NullPointerException.class,
                () -> RestHttpClient.builder().assembler(null, new NoContentRequestAssembler()));
        assertThrows(NullPointerException.class,
                () -> RestHttpClient.builder().assembler(UnregisteredOptions.class, null));
    }

    @Test
    @DisplayName("选项为 null 拒绝")
    void nullOptionsRejected() {
        RestHttpClient client = RestHttpClient.builder().engine(new CapturingEngine()).build();

        assertThrows(NullPointerException.class,
                () -> client.request("http://example.com/api", HttpRequestMethod.GET, null));
    }

    @Test
    @DisplayName("baseUrl 去尾部斜杠后与路径拼接一次")
    void baseUrlJoinedWithNormalizedSlashes() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl("http://example.com/api/").build();

        client.get("/users");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api/users", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("路径缺前导斜杠时补齐拼接")
    void baseUrlSuppliesLeadingSlash() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl("http://example.com/api").build();

        client.get("users");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api/users", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("空串路径表示无子路径，直接以 baseUrl 发送")
    void emptyPathUsesBaseUrl() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl("http://example.com/api/").build();

        client.get("");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("单个斜杠路径表示无子路径，直接以 baseUrl 发送")
    void rootSlashPathUsesBaseUrl() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl("http://example.com/api/").build();

        client.get("/");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("未配置 baseUrl 时空串路径原样透传由引擎校验")
    void emptyPathWithoutBaseUrlPassedThrough() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.get("");

        assertNotNull(engine.lastRequest);
        assertEquals("", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("配置 baseUrl 时 path 为 null 仍拒绝")
    void nullPathRejectedWithBaseUrl() {
        RestHttpClient client = RestHttpClient.builder()
                .engine(new CapturingEngine())
                .baseUrl("http://example.com/api")
                .build();

        assertThrows(NullPointerException.class, () -> client.get(null));
    }

    @Test
    @DisplayName("baseUrl 拼接后选项查询参数仍并入目标")
    void baseUrlJoinedThenOptionsParamsMerged() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl("http://example.com/api/").build();

        client.get("/users", new RequestOptions().queryParam("page", "2"));

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/api/users?page=2",
                engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("未设置 baseUrl 时路径原样透传由引擎校验")
    void noBaseUrlPassesThrough() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.get("http://example.com/users");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/users", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("空串 baseUrl 与 null 同口径按无 baseUrl 处理")
    void emptyBaseUrlTreatedAsAbsent() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl("").build();

        client.get("http://example.com/users");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/users", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("baseUrl 设为 null 按无 baseUrl 处理")
    void nullBaseUrlTreatedAsAbsent() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).baseUrl(null).build();

        client.get("http://example.com/users");

        assertNotNull(engine.lastRequest);
        assertEquals("http://example.com/users", engine.lastRequest.requestLine().target().raw());
    }

    @Test
    @DisplayName("未设置序列化器时采用默认 Jackson 序列化器")
    void defaultSerializerUsedWhenAbsent() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        client.post("http://example.com/api", new JsonRequestOptions(Map.of("name", "turbo")));

        assertNotNull(engine.lastRequest);
        assertTrue(new String(engine.lastRequest.content(), StandardCharsets.UTF_8).contains("\"name\":\"turbo\""));
    }

    @Test
    @DisplayName("自定义序列化器生效")
    void customSerializerUsed() {
        CapturingEngine engine = new CapturingEngine();
        JsonSerializer serializer = new JsonSerializer() {
            @Override
            public <T> T mapToBean(Map<String, Object> map, Class<T> beanClass) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Map<?, ?> beanToMap(Object bean) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String beanToJson(Object bean) {
                return "custom-" + bean;
            }

            @Override
            public <T> T jsonToBean(String json, Class<T> beanClass) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Map<?, ?> jsonToMap(String json) {
                throw new UnsupportedOperationException();
            }

            @Override
            public <T> List<T> jsonToList(String json, Class<T> beanClass) {
                throw new UnsupportedOperationException();
            }

            @Override
            public <T> T deepinClone(T bean) {
                throw new UnsupportedOperationException();
            }

            @Override
            public <T> T jsonUpdateBean(String json, T bean) {
                throw new UnsupportedOperationException();
            }
        };
        RestHttpClient client = RestHttpClient.builder()
                .engine(engine)
                .jsonSerializer(serializer)
                .build();

        client.post("http://example.com/api", new JsonRequestOptions("payload"));

        assertNotNull(engine.lastRequest);
        assertEquals("custom-payload", new String(engine.lastRequest.content(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("建造者未设置引擎时拒绝构建")
    void builderWithoutEngineRejected() {
        assertThrows(IllegalStateException.class, () -> RestHttpClient.builder().build());
    }

    @Test
    @DisplayName("建造者设置引擎为 null 拒绝")
    void builderNullEngineRejected() {
        assertThrows(NullPointerException.class, () -> RestHttpClient.builder().engine(null));
    }

    @Test
    @DisplayName("建造者设置序列化器为 null 拒绝")
    void builderNullSerializerRejected() {
        assertThrows(NullPointerException.class, () -> RestHttpClient.builder().jsonSerializer(null));
    }

    @Test
    @DisplayName("path 为 null 拒绝")
    void nullPathRejected() {
        RestHttpClient client = RestHttpClient.builder().engine(new CapturingEngine()).build();
        assertThrows(NullPointerException.class, () -> client.get(null));
    }

    @Test
    @DisplayName("端到端：POST JSON 请求体与 Content-Type 到达服务端，响应体透出")
    void postJsonEndToEnd() throws IOException {
        Map<String, String> seen = Collections.synchronizedMap(new HashMap<>());
        HttpServer server = newServer(seen);
        int port = server.getAddress().getPort();
        RestHttpClient client = RestHttpClient.builder()
                .engine(newEngine())
                .baseUrl("http://127.0.0.1:" + port)
                .build();

        ClientResult result = client.post("/echo", new JsonRequestOptions(Map.of("name", "turbo")));

        assertEquals("POST", seen.get("method"));
        assertEquals("application/json; charset=UTF-8", seen.get("content-type"));
        assertTrue(seen.get("body").contains("\"name\":\"turbo\""));
        assertEquals(StatusLine.OK.code(), result.response().statusLine().code());
        assertEquals("echo-ok", result.string());
    }

    @Test
    @DisplayName("端到端：GET 无请求体不带 Content-Type")
    void getWithoutBodyEndToEnd() throws IOException {
        Map<String, String> seen = Collections.synchronizedMap(new HashMap<>());
        HttpServer server = newServer(seen);
        int port = server.getAddress().getPort();
        RestHttpClient client = RestHttpClient.builder()
                .engine(newEngine())
                .baseUrl("http://127.0.0.1:" + port)
                .build();

        ClientResult result = client.get("/echo");

        assertEquals("GET", seen.get("method"));
        assertNull(seen.get("content-type"));
        assertEquals("", seen.get("body"));
        assertEquals(StatusLine.OK.code(), result.response().statusLine().code());
    }

    @Test
    @DisplayName("响应内容透出引擎返回值")
    void responsePassedThroughFromEngine() {
        CapturingEngine engine = new CapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        ClientResult result = client.get("http://example.com/api");

        assertEquals("fake-body", result.string());
        assertEquals("fake-body", new String(result.bytes(), StandardCharsets.UTF_8));
        assertEquals(StatusLine.OK.code(), result.response().statusLine().code());
    }
}
