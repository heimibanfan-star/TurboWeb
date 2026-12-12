package top.turboweb.http.server.channel;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpServerCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.server.config.ServerConfig;
import top.turboweb.http.server.ServerApplicationManager;
import top.turboweb.server.application.ServerApplication;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 连接管道装配：限流最前、编解码居中、应用最后，这是 http/1.1 路径的结构契约。
 */
class ServerChannelInitializerTest {

    /** 只留装配痕迹的运行时替身，configure 被调用即在 events 里落一条 */
    private static final class MarkerApplication implements ServerApplication {
        private final List<String> events;
        private final String name;

        MarkerApplication(String name, List<String> events) {
            this.name = name;
            this.events = events;
        }

        @Override
        public void configure(ChannelPipeline pipeline) {
            events.add("configure:" + name);
            pipeline.addLast(new TestMarkerHandler());
        }

        @Override
        public void close() {
        }
    }

    /**
     * 具名替身处理器：pipeline 迭代出的 handler 类型是运行时具体类，
     * indexOf 按 Class.equals 比较，匿名子类不会命中父类，因此替身必须具名
     */
    private static final class TestMarkerHandler extends ChannelInboundHandlerAdapter {
    }

    private static ServerConfig plainHttp11Config() {
        return ServerConfig.builder().maxContentLength(2048).build();
    }

    private static List<Class<?>> handlerClasses(EmbeddedChannel channel) {
        List<Class<?>> classes = new ArrayList<>();
        for (java.util.Map.Entry<String, ChannelHandler> entry : channel.pipeline()) {
            classes.add(entry.getValue().getClass());
        }
        return classes;
    }

    @Test
    @DisplayName("构造参数为null立即抛NPE")
    void constructorRejectsNulls() {
        ServerApplicationManager manager = new ServerApplicationManager();
        ConnectLimiterChannelHandler limiter = new ConnectLimiterChannelHandler(10);
        ServerConfig config = plainHttp11Config();

        assertThrows(NullPointerException.class, () -> new ServerChannelInitializer(null, limiter, config));
        assertThrows(NullPointerException.class, () -> new ServerChannelInitializer(manager, null, config));
        assertThrows(NullPointerException.class, () -> new ServerChannelInitializer(manager, limiter, null));
    }

    @Test
    @DisplayName("http/1.1装配顺序：限流最前、出站门、codec、入站门、应用")
    void assemblesHttp11PipelineInOrder() {
        List<String> events = new ArrayList<>();
        ServerApplicationManager manager = new ServerApplicationManager();
        manager.addLast(new MarkerApplication("marker", events));
        ServerChannelInitializer initializer =
                new ServerChannelInitializer(manager, new ConnectLimiterChannelHandler(10), plainHttp11Config());

        EmbeddedChannel channel = new EmbeddedChannel(initializer);
        try {
            channel.runPendingTasks();
            channel.checkException();

            assertEquals(List.of("configure:marker"), events, "运行时管理器必须在协议层之后被委托");

            List<Class<?>> classes = handlerClasses(channel);
            int limiterIndex = classes.indexOf(ConnectLimiterChannelHandler.class);
            int gateIndex = classes.indexOf(OutboundGateChannelHandler.class);
            int codecIndex = classes.indexOf(HttpServerCodec.class);
            // 入站门与 codec 成对出现，按 configureHttp11 顺序 codec 在前
            assertTrue(limiterIndex == 0, "限流器必须是管道首位，实际管道: " + classes);
            assertTrue(gateIndex > limiterIndex && gateIndex < codecIndex,
                    "出站门必须排在限流之后编解码之前，实际管道: " + classes);
            assertTrue(codecIndex > limiterIndex, "编解码器必须排在限流之后");
            assertTrue(codecIndex >= 0 && classes.indexOf(InboundGateChannelHandler.class) > codecIndex,
                    "入站门必须排在编解码之后");
            assertTrue(classes.indexOf(TestMarkerHandler.class) > classes.indexOf(InboundGateChannelHandler.class),
                    "应用处理器必须排在协议层之后");
        } finally {
            channel.close();
        }
    }

    @Test
    @DisplayName("配置空闲回收阈值时，空闲处理器装配在入站门之后应用之前")
    void assemblesIdleCloseHandlerWhenConfigured() {
        List<String> events = new ArrayList<>();
        ServerApplicationManager manager = new ServerApplicationManager();
        manager.addLast(new MarkerApplication("marker", events));
        ServerConfig config = ServerConfig.builder().maxContentLength(2048).idleCloseTime(30000).build();
        ServerChannelInitializer initializer =
                new ServerChannelInitializer(manager, new ConnectLimiterChannelHandler(10), config);

        EmbeddedChannel channel = new EmbeddedChannel(initializer);
        try {
            channel.runPendingTasks();
            channel.checkException();

            List<Class<?>> classes = handlerClasses(channel);
            int idleIndex = classes.indexOf(IdleCloseChannelHandler.class);
            assertTrue(idleIndex > classes.indexOf(InboundGateChannelHandler.class),
                    "空闲处理器必须排在入站门之后，实际管道: " + classes);
            assertTrue(classes.indexOf(TestMarkerHandler.class) > idleIndex,
                    "空闲处理器必须排在应用之前，实际管道: " + classes);
        } finally {
            channel.close();
        }
    }

    @Test
    @DisplayName("缺省启用空闲回收，空闲处理器默认装配")
    void idleCloseHandlerAssembledByDefault() {
        ServerApplicationManager manager = new ServerApplicationManager();
        ServerChannelInitializer initializer =
                new ServerChannelInitializer(manager, new ConnectLimiterChannelHandler(10), plainHttp11Config());

        EmbeddedChannel channel = new EmbeddedChannel(initializer);
        try {
            channel.runPendingTasks();
            channel.checkException();

            assertTrue(handlerClasses(channel).indexOf(IdleCloseChannelHandler.class) >= 0,
                    "缺省空闲回收启用时必须装配空闲处理器");
        } finally {
            channel.close();
        }
    }

    @Test
    @DisplayName("空闲回收阈值配为0表示不启用，不装配空闲处理器")
    void idleCloseHandlerNotAssembledWhenDisabled() {
        ServerApplicationManager manager = new ServerApplicationManager();
        ServerConfig config = ServerConfig.builder().maxContentLength(2048).idleCloseTime(0).build();
        ServerChannelInitializer initializer =
                new ServerChannelInitializer(manager, new ConnectLimiterChannelHandler(10), config);

        EmbeddedChannel channel = new EmbeddedChannel(initializer);
        try {
            channel.runPendingTasks();
            channel.checkException();

            List<Class<?>> classes = handlerClasses(channel);
            assertEquals(-1, classes.indexOf(IdleCloseChannelHandler.class),
                    "阈值为0时不得装配空闲处理器，实际管道: " + classes);
            assertTrue(classes.indexOf(InboundGateChannelHandler.class) >= 0,
                    "不启用空闲回收不影响入站门装配");
        } finally {
            channel.close();
        }
    }
}
