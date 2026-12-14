package top.turboweb.http.testkit;

import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.context.HttpContext;
import top.turboweb.http.orchestrator.parser.v2.FormContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpBodyFeed;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParser;
import top.turboweb.http.orchestrator.parser.v2.HttpContentParserManager;
import top.turboweb.http.orchestrator.parser.v2.JsonContentParserFactory;
import top.turboweb.http.orchestrator.parser.v2.VoidContentParser;
import top.turboweb.http.orchestrator.RequestOrchestrator;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.http.server.inbound.GateInboundHttpData;
import top.turboweb.server.application.ResourceManager;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 上下文契约夹具：按编排器的装配口径把 Netty 请求转化为上下文的对外契约对象，
 * 供需要真实 {@link HttpContext}（而非代理替身）的用例复用。
 *
 * <p>转化口径与生产一致：{@link #content} 按请求头声明的内容类型分派解析器产出请求体内容，
 * HEAD 请求无请求体，内容为 {@code null} 装配为无体消息；{@link #message} 再连同请求把内容装配为
 * 请求消息。需要自行指定内容的用例取三参形态。
 *
 * <p>与生产的差异只在解析器管理器按调用现场建立（内置表单与JSON工厂，不持有自定义工厂），
 * 夹具不额外注册自定义解析器工厂；需要钉自定义解析器的用例直接构造
 * {@link HttpContentParserManager}。
 */
public final class Contexts {

    private Contexts() {
    }

    /**
     * 建立请求消息：请求方式、请求头、请求地址与请求体内容，
     * 请求体按请求头声明的内容类型解析，查询参数按给定缺省字符集解码。
     *
     * @param request        请求对象
     * @param defaultCharset 装配期缺省字符集
     * @return 请求消息
     */
    public static HttpRequestMessage<?> message(FullHttpRequest request, Charset defaultCharset) {
        return message(request, content(request, defaultCharset), defaultCharset);
    }

    /**
     * 建立请求消息：请求方式、请求头、请求地址与给定请求体内容，
     * 查询参数按给定缺省字符集解码。
     *
     * @param request        请求对象
     * @param content        请求体内容，无请求体时为 {@code null}
     * @param defaultCharset 装配期缺省字符集
     * @return 请求消息
     */
    public static HttpRequestMessage<?> message(FullHttpRequest request, Object content, Charset defaultCharset) {
        return RequestOrchestrator.assembleMessage(request, content, defaultCharset);
    }

    /**
     * 解析请求体为内容对象：按内容类型建立解析器，经喂入桥逐块交付并收口取内容，
     * 用毕销毁解析器。
     *
     * @param request        请求对象
     * @param defaultCharset 装配期缺省字符集
     * @return 内容对象；HEAD 请求或未命中解析器时返回 {@code null}
     */
    public static Object content(FullHttpRequest request, Charset defaultCharset) {
        if (HttpMethod.HEAD == request.method()) {
            return null;
        }
        GateInboundHttpData carrier = Carriers.of(request);
        HttpContentParserManager manager = new HttpContentParserManager(defaultCharset,
                List.of(new FormContentParserFactory(), new JsonContentParserFactory()),
                parserResourceProvider());
        HttpContentParser parser = manager.newParser(carrier.request());
        if (parser == VoidContentParser.INSTANCE) {
            return null;
        }
        try {
            return new HttpBodyFeed().feed(parser, carrier.receiveBody());
        } finally {
            parser.destroy();
        }
    }

    /** 解析器资源视图：以内置空间登记同步卸载执行器，供内置解析器工厂按名取用。 */
    private static ResourceProvider parserResourceProvider() {
        Map<String, AutoCloseable> builtins = new LinkedHashMap<>();
        builtins.put(ResourceNames.TASK_OFFLOAD_THREAD_POOL, Stubs.directExecutor());
        return new ResourceManager.Builder().build(builtins);
    }
}