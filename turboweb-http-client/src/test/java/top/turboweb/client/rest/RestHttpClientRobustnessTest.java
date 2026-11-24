package top.turboweb.client.rest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.core.HttpClientEngine;
import top.turboweb.client.core.ReactiveClientConfig;
import top.turboweb.client.core.ReactiveHttpClientEngine;
import top.turboweb.client.core.StreamHandle;
import top.turboweb.client.core.StreamHandler;
import top.turboweb.client.rest.assembler.AbstractRequestAssembler;
import top.turboweb.client.rest.options.AbstractRequestOptions;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RestHttpClient 的鲁棒性与并发边界用例：钉住异常透出、响应透出、建造者复用、
 * 并发调用与选项不被装配改写的契约。
 */
class RestHttpClientRobustnessTest {

    /**
     * 线程安全的捕获引擎：按线程记录最近一次请求并计数，返回固定响应，不发起真实传输。
     */
    private static final class PerThreadCapturingEngine implements HttpClientEngine {

        private final AtomicInteger callCount = new AtomicInteger();

        private final ThreadLocal<ByteRequestMessage> lastRequest = new ThreadLocal<>();

        @Override
        public ByteResponseMessage request(ByteRequestMessage request) {
            callCount.incrementAndGet();
            lastRequest.set(request);
            return new ByteResponseMessage(StatusLine.OK, "fake-body".getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public StreamHandle stream(ByteRequestMessage request, StreamHandler handler) {
            throw new UnsupportedOperationException("捕获引擎不支持流式请求");
        }

        @Override
        public void close() {
        }

        ByteRequestMessage lastRequest() {
            return lastRequest.get();
        }
    }

    /**
     * 抛异常的引擎：用于钉住传输异常原样透出。
     */
    private static final class ThrowingEngine implements HttpClientEngine {

        private final AtomicInteger callCount = new AtomicInteger();

        @Override
        public ByteResponseMessage request(ByteRequestMessage request) {
            callCount.incrementAndGet();
            throw new IllegalStateException("transport down");
        }

        @Override
        public StreamHandle stream(ByteRequestMessage request, StreamHandler handler) {
            throw new UnsupportedOperationException("抛异常引擎不支持流式请求");
        }

        @Override
        public void close() {
        }
    }

    /**
     * 固定状态码的引擎：用于钉住非 2xx 响应原样透出。
     */
    private static final class FixedStatusEngine implements HttpClientEngine {

        private final int statusCode;

        FixedStatusEngine(int statusCode) {
            this.statusCode = statusCode;
        }

        @Override
        public ByteResponseMessage request(ByteRequestMessage request) {
            return new ByteResponseMessage(
                    StatusLine.of(statusCode, "custom"), "error-body".getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public StreamHandle stream(ByteRequestMessage request, StreamHandler handler) {
            throw new UnsupportedOperationException("固定状态引擎不支持流式请求");
        }

        @Override
        public void close() {
        }
    }

    /**
     * 记录序列化器入参的自定义装配器：用于钉住客户端把自身序列化器传给装配器。
     */
    private static final class SerializerRecordingAssembler
            extends AbstractRequestAssembler<UnregisteredOptions> {

        private final AtomicReference<JsonSerializer> seenSerializer = new AtomicReference<>();

        @Override
        protected ByteRequestMessage doAssemble(RequestTarget requestTarget, HttpRequestMethod method,
                                                UnregisteredOptions options, JsonSerializer jsonSerializer) {
            seenSerializer.set(jsonSerializer);
            return new ByteRequestMessage(new RequestLine(method, requestTarget),
                    "custom".getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public Class<UnregisteredOptions> focusedOptionsClass() {
            return UnregisteredOptions.class;
        }
    }

    /**
     * 无内置装配器的自定义请求选项：配合自定义装配器登记使用。
     */
    private static final class UnregisteredOptions extends AbstractRequestOptions<UnregisteredOptions> {
    }

    @Test
    @DisplayName("传输异常原样透出且每次调用只发送一次")
    void transportExceptionPropagatesUnwrapped() {
        ThrowingEngine engine = new ThrowingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> client.post("http://example.com/api", new RequestOptions()));

        assertEquals("transport down", thrown.getMessage());
        assertEquals(1, engine.callCount.get());
    }

    @Test
    @DisplayName("非 2xx 响应不降级，状态行与响应体原样透出")
    void non2xxResponsePassedThrough() {
        RestHttpClient client = RestHttpClient.builder().engine(new FixedStatusEngine(404)).build();

        ClientResult result = client.get("http://example.com/not-found");

        assertEquals(404, result.response().statusLine().code());
        assertEquals("error-body", result.string());
    }

    @Test
    @DisplayName("请求方式为 null 时拒绝且不触达引擎")
    void nullMethodRejectedWithoutTransport() {
        PerThreadCapturingEngine engine = new PerThreadCapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();

        assertThrows(NullPointerException.class,
                () -> client.request("http://example.com/api", null, new RequestOptions()));
        assertEquals(0, engine.callCount.get());
    }

    @Test
    @DisplayName("同一建造者可多次构建，先后产出的客户端互不影响")
    void builderBuildsIndependentClients() {
        PerThreadCapturingEngine firstEngine = new PerThreadCapturingEngine();
        PerThreadCapturingEngine secondEngine = new PerThreadCapturingEngine();
        RestHttpClient.Builder builder = RestHttpClient.builder()
                .assembler(UnregisteredOptions.class, new SerializerRecordingAssembler());

        RestHttpClient first = builder.engine(firstEngine).baseUrl("http://first.example").build();
        RestHttpClient second = builder.engine(secondEngine).baseUrl("http://second.example").build();

        first.get("/api");
        second.get("/api");

        assertEquals("http://first.example/api", firstEngine.lastRequest().requestLine().target().raw());
        assertEquals("http://second.example/api", secondEngine.lastRequest().requestLine().target().raw());
    }

    @Test
    @DisplayName("客户端把自身序列化器传给自定义装配器")
    void clientSerializerHandedToCustomAssembler() {
        SerializerRecordingAssembler assembler = new SerializerRecordingAssembler();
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
                throw new UnsupportedOperationException();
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
                .engine(new PerThreadCapturingEngine())
                .jsonSerializer(serializer)
                .assembler(UnregisteredOptions.class, assembler)
                .build();

        client.post("http://example.com/api", new UnregisteredOptions());

        assertSame(serializer, assembler.seenSerializer.get());
    }

    @Test
    @DisplayName("发送不改写选项：请求头与查询参数保持调用前快照")
    void sendingDoesNotMutateOptions() {
        PerThreadCapturingEngine engine = new PerThreadCapturingEngine();
        RestHttpClient client = RestHttpClient.builder().engine(engine).build();
        JsonRequestOptions options = new JsonRequestOptions(Map.of("name", "turbo"))
                .queryParam("page", "2")
                .addHeader("X-A", "1");

        client.post("http://example.com/api", options);

        assertNotNull(engine.lastRequest());
        assertEquals("application/json; charset=UTF-8", engine.lastRequest().headers().get("Content-Type"));
        assertFalse(options.headers().contains("Content-Type"));
        assertEquals(Map.of("page", "2"), options.queryParams());
        assertEquals("1", options.headers().get("X-A"));
    }

    @Test
    @DisplayName("同一客户端并发调用各自组装正确目标且计数与调用数一致")
    void concurrentCallsKeepTargetsAndCount() throws InterruptedException {
        PerThreadCapturingEngine engine = new PerThreadCapturingEngine();
        RestHttpClient client = RestHttpClient.builder()
                .engine(engine)
                .baseUrl("http://example.com/api/")
                .build();
        int threads = 8;
        int callsPerThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                int threadIndex = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    String lastTarget = null;
                    for (int i = 0; i < callsPerThread; i++) {
                        String path = "/users/" + threadIndex + "/" + i;
                        client.get(path, new RequestOptions().queryParam("seq", String.valueOf(i)));
                        lastTarget = engine.lastRequest().requestLine().target().raw();
                    }
                    return lastTarget;
                }));
            }
            start.countDown();
            for (Future<String> future : futures) {
                String lastTarget = future.get(30, TimeUnit.SECONDS);
                assertTrue(lastTarget.startsWith("http://example.com/api/users/"));
            }
        } catch (Exception e) {
            throw new IllegalStateException("并发调用失败", e);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(threads * callsPerThread, engine.callCount.get());
    }

    @Test
    @DisplayName("端到端：服务端 5xx 不抛异常，状态码与响应体透出")
    void errorStatusEndToEnd() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            server.createContext("/fail", exchange -> {
                byte[] response = "unavailable".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
            ReactiveHttpClientEngine engine = ReactiveHttpClientEngine.builder()
                    .config(ReactiveClientConfig.builder().build())
                    .build();
            try {
                RestHttpClient client = RestHttpClient.builder()
                        .engine(engine)
                        .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                        .build();

                ClientResult result = client.get("/fail");

                assertEquals(503, result.response().statusLine().code());
                assertEquals("unavailable", result.string());
            } finally {
                engine.close();
            }
        } finally {
            server.stop(0);
        }
    }
}
