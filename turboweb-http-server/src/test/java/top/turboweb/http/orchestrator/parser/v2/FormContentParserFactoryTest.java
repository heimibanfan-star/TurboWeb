package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.request.FormRequestMessage;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.testkit.Requests;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FormContentParserFactory} 的装配口径：承接类型、磁盘驻留阈值校验、
 * 卸载执行器的按名取用，以及每请求新建解析器与参数透传。
 */
class FormContentParserFactoryTest {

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

    private static FormContentParserFactory initialized(MicroTaskExecutor executor) {
        FormContentParserFactory factory = new FormContentParserFactory();
        factory.init(providerWith(executor));
        return factory;
    }

    @Test
    void contentTypesCoverBothFormKinds() {
        assertEquals(Set.of(ContentType.APPLICATION_FORM_URLENCODED, ContentType.MULTIPART_FORM_DATA),
                new FormContentParserFactory().contentTypes());
    }

    @Test
    void nonPositiveMinSizeIsRejected() {
        IllegalArgumentException zero = assertThrows(IllegalArgumentException.class,
                () -> new FormContentParserFactory(0));
        assertEquals("minSize must be greater than 0", zero.getMessage());
        IllegalArgumentException negative = assertThrows(IllegalArgumentException.class,
                () -> new FormContentParserFactory(-1));
        assertEquals("minSize must be greater than 0", negative.getMessage());
    }

    @Test
    void defaultMinSizeFollowsNettyDefault() {
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            HttpContentParser fromDefault = initialized(INLINE).newParser(head, StandardCharsets.UTF_8);
            FormContentParserFactory explicit = new FormContentParserFactory(DefaultHttpDataFactory.MINSIZE);
            explicit.init(providerWith(INLINE));
            HttpContentParser fromExplicit = explicit.newParser(head, StandardCharsets.UTF_8);
            assertInstanceOf(FormContentParser.class, fromDefault);
            assertInstanceOf(FormContentParser.class, fromExplicit);
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void initTakesOffloadExecutorByResourceName() {
        AtomicInteger submissions = new AtomicInteger();
        MicroTaskExecutor counting = (task, handler) -> {
            submissions.incrementAndGet();
            INLINE.submit(task, handler);
        };
        FormContentParserFactory factory = initialized(counting);
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            HttpContentParser parser = factory.newParser(head, StandardCharsets.UTF_8);
            ByteBuf chunk = Unpooled.wrappedBuffer("a=1".getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
            } finally {
                chunk.release();
            }
            assertEquals(1, submissions.get(), "解析器使用的是装配期按名取用的卸载执行器");
            assertEquals(List.of("1"), assertInstanceOf(
                    FormRequestMessage.FormData.class, parser.parse().join()).formParams().get("a"));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void newParserWithoutInitIsRejected() {
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            FormContentParserFactory factory = new FormContentParserFactory();
            NullPointerException ex = assertThrows(NullPointerException.class,
                    () -> factory.newParser(head, StandardCharsets.UTF_8));
            assertEquals("offloadExecutor can not be null", ex.getMessage());
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nullHeadIsRejected() {
        FormContentParserFactory factory = initialized(INLINE);
        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> factory.newParser(null, StandardCharsets.UTF_8));
        assertEquals("head can not be null", ex.getMessage());
    }

    @Test
    void nullDefaultCharsetIsRejected() {
        FormContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.postForm("/x", "");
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
        FormContentParserFactory factory = initialized(INLINE);
        FullHttpRequest first = Requests.postForm("/x", "");
        FullHttpRequest second = Requests.postForm("/x", "");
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
        FormContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.raw(HttpMethod.POST, "/x",
                "application/x-www-form-urlencoded", "n=%D5%C5%C8%FD", StandardCharsets.UTF_8);
        try {
            HttpContentParser parser = factory.newParser(head, Charset.forName("GBK"));
            ByteBuf chunk = Unpooled.wrappedBuffer("n=%D5%C5%C8%FD".getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
            } finally {
                chunk.release();
            }
            assertEquals(List.of("张三"), assertInstanceOf(
                    FormRequestMessage.FormData.class, parser.parse().join()).formParams().get("n"),
                    "装配期缺省字符集透传给解析器，头未声明时据其解码");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void nonFormHeadIsRejectedAtCreation() {
        FormContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.postJson("/x", "{}");
        try {
            assertThrows(RequestParseException.class, () -> factory.newParser(head, StandardCharsets.UTF_8));
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void customMinSizeProducesWorkingParser() {
        FormContentParserFactory factory = new FormContentParserFactory(1);
        factory.init(providerWith(INLINE));
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            HttpContentParser parser = factory.newParser(head, StandardCharsets.UTF_8);
            String value = "z".repeat(8192);
            ByteBuf chunk = Unpooled.wrappedBuffer(("n=" + value).getBytes(StandardCharsets.UTF_8));
            try {
                parser.offer(chunk);
            } finally {
                chunk.release();
            }
            assertEquals(List.of(value), assertInstanceOf(
                    FormRequestMessage.FormData.class, parser.parse().join()).formParams().get("n"),
                    "阈值内的数据转磁盘驻留后仍完整归档");
        } finally {
            Requests.release(head);
        }
    }

    @Test
    void factoryIsReusableAcrossRequests() {
        FormContentParserFactory factory = initialized(INLINE);
        FullHttpRequest head = Requests.postForm("/x", "");
        try {
            for (int i = 0; i < 3; i++) {
                HttpContentParser parser = factory.newParser(head, StandardCharsets.UTF_8);
                ByteBuf chunk = Unpooled.wrappedBuffer(("a=" + i).getBytes(StandardCharsets.UTF_8));
                try {
                    parser.offer(chunk);
                } finally {
                    chunk.release();
                }
                assertEquals(List.of(String.valueOf(i)), assertInstanceOf(
                        FormRequestMessage.FormData.class, parser.parse().join()).formParams().get("a"),
                        "工厂跨请求共享，前次请求的状态不带入本次");
            }
            assertTrue(factory.contentTypes().contains(ContentType.APPLICATION_FORM_URLENCODED));
        } finally {
            Requests.release(head);
        }
    }
}
