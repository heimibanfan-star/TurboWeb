package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.testkit.Requests;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link JsonContentParserFactory} 的装配口径：承接类型、卸载执行器的按名取用、
 * 每请求新建解析器与参数透传、非 JSON 请求头在创建期拒绝。
 */
class JsonContentParserFactoryTest {

    /** 就地执行器：提交即在调用线程执行，用于不关心线程归属的装配用例。 */
    private static final MicroTaskExecutor INLINE = (task, handler) -> {
        try {
            task.run();
        } finally {
            handler.onFinally(new MicroTaskExecutor.FinallySignal(
                    MicroTaskExecutor.FinallySignal.CallbackThread.WORKER, MicroTaskExecutor.FinallyType.EXECUTED));
        }
    };

    private static ResourceProvider providerWith(MicroTaskExecutor executor) {
        return new ResourceManager.Builder().build(
                Map.of(ResourceNames.TASK_OFFLOAD_THREAD_POOL, executor));
    }

    private static JsonContentParserFactory initialized(MicroTaskExecutor executor) {
        JsonContentParserFactory factory = new JsonContentParserFactory();
        factory.init(providerWith(executor));
        return factory;
    }

    @Test
    void contentTypesCoverApplicationJson() {
        assertEquals(Set.of(ContentType.APPLICATION_JSON), new JsonContentParserFactory().contentTypes());
    }

    @Test
    void initTakesOffloadExecutorByResourceName() {
        AtomicInteger submissions = new AtomicInteger();
        MicroTaskExecutor counting = (task, handler) -> {
            submissions.incrementAndGet();
            INLINE.submit(task, handler);
        };
        JsonContentParserFactory factory = initialized(counting);
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            HttpContentParser parser = factory.newParser(head, StandardCharsets.UTF_8);
            ByteBuf chunk = Unpooled.wrappedBuffer("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
            } finally {
                chunk.release();
            }
            assertEquals("{\"a\":1}", parser.parse().join());
            assertEquals(1, submissions.get(), "解析器使用的是装配期按名取用的卸载执行器");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void newParserWithoutInitIsRejected() {
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            JsonContentParserFactory factory = new JsonContentParserFactory();
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> factory.newParser(head, StandardCharsets.UTF_8));
            assertEquals("offloadExecutor can not be null", ex.getMessage());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nullHeadIsRejected() {
        JsonContentParserFactory factory = initialized(INLINE);
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> factory.newParser(null, StandardCharsets.UTF_8));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void nullDefaultCharsetIsRejected() {
        JsonContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> factory.newParser(head, null));
            assertEquals("defaultCharset can not be null", ex.getMessage());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void eachRequestGetsItsOwnParser() {
        JsonContentParserFactory factory = initialized(INLINE);
        FullHttpRequest first = Requests.postJson("/x", "{}");
        FullHttpRequest second = Requests.postJson("/x", "{}");
        try {
            HttpContentParser firstParser = factory.newParser(first, StandardCharsets.UTF_8);
            HttpContentParser secondParser = factory.newParser(second, StandardCharsets.UTF_8);
            assertNotSame(firstParser, secondParser, "解析器每请求新建，请求态不跨请求共享");
        } finally {
            Requests.release(first);
            Requests.release(second);
        }
    }

    @Test
    void defaultCharsetIsPassedThroughToParser() {
        JsonContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                "application/json", "", StandardCharsets.UTF_8);
        try {
            HttpContentParser parser = factory.newParser(head, Charset.forName("GBK"));
            ByteBuf chunk = Unpooled.wrappedBuffer("{\"n\":\"张三\"}".getBytes(Charset.forName("GBK")));
            try {
                parser.offer(chunk);
            } finally {
                chunk.release();
            }
            assertEquals("{\"n\":\"张三\"}", parser.parse().join(),
                    "装配期缺省字符集透传给解析器，头未声明时据其解码");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nonJsonHeadIsRejectedAtCreation() {
        JsonContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            assertThrows(RequestParseException.class, () -> factory.newParser(head, StandardCharsets.UTF_8));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void factoryIsReusableAcrossRequests() {
        JsonContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            for (int i = 0; i < 3; i++) {
                HttpContentParser parser = factory.newParser(head, StandardCharsets.UTF_8);
                ByteBuf chunk = Unpooled.wrappedBuffer(("{\"a\":" + i + "}").getBytes(StandardCharsets.UTF_8));
                try {
                    parser.offer(chunk);
                } finally {
                    chunk.release();
                }
                assertEquals("{\"a\":" + i + "}", parser.parse().join(),
                        "工厂跨请求共享，前次请求的状态不带入本次");
            }
            assertInstanceOf(JsonContentParser.class, factory.newParser(head, StandardCharsets.UTF_8));
        } finally {
            Requests.release(head);
        }
    }
}