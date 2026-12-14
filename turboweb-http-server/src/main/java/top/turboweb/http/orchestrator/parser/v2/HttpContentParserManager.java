package top.turboweb.http.orchestrator.parser.v2;

import io.netty.handler.codec.http.HttpRequest;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.orchestrator.parser.HttpRequestHelper;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * {@code HttpContentParserManager} 按请求头声明的 Content-Type 路由到内容解析器工厂，
 * 为每次请求产出一个独占的解析器实例。
 *
 * <p><b>路由与降级：</b>按归一化 MIME 类型哈希定位工厂，命中则由工厂新建解析器；
 * 请求头未声明类型、或无工厂承接该类型时，降级为 {@link VoidContentParser#INSTANCE}，
 * 请求体不解析、分块交付即丢弃，请求以无内容形态继续处理。
 *
 * <p><b>注册约束：</b>多个工厂声明同一类型时构造期抛出 {@link IllegalArgumentException}。
 * 类型匹配一律转小写后比较（大小写不敏感），MIME 类型之外的编码段（charset 等）不参与路由。
 *
 * <p><b>缺省字符集：</b>装配期判定一次并持有，随每次创建透传给命中的工厂，
 * 由各内容对象按"请求头声明优先、缺省回落"口径解码请求体。
 *
 * <p><b>资源注入：</b>注册校验通过后，构造期按传入顺序对每个工厂调用一次
 * {@link HttpContentParserFactory#init(ResourceProvider)}，注入与管理器相同的资源提供者。
 *
 * <p>本管理器构造后只读，可跨请求共享、多线程并发调用；产出的解析器单请求独占。
 * 资源由解析器独占持有，请求编排器在请求处理结束后统一调用 {@link HttpContentParser#destroy()} 释放；
 * 内容对象只是数据视图，不背负释放义务。
 */
public class HttpContentParserManager {

    /** 内容解析器工厂：键为归一化（转小写）的 MIME 类型，构造期建立后只读 */
    private final Map<String, HttpContentParserFactory> parserFactories;

    /** 装配期判定的缺省解码字符集，随每次创建透传给命中的工厂 */
    private final Charset defaultCharset;

    /**
     * 建立解析器管理器，注册解析器工厂并向全部工厂注入资源提供者。
     * <p>
     * 注册校验通过后，按传入顺序对每个工厂调用一次
     * {@link HttpContentParserFactory#init(ResourceProvider)}；任一工厂初始化抛出异常时
     * 异常原样传播，构造失败。
     * </p>
     *
     * @param defaultCharset   请求头未声明 charset 时的缺省解码编码，不能为 {@code null}
     * @param parserFactories  解析器工厂列表，可为空列表但不能为 {@code null}
     * @param resourceProvider 资源提供者，注入给全部工厂，不能为 {@code null}
     * @throws NullPointerException     当任一参数为 {@code null} 时抛出
     * @throws IllegalArgumentException 当多个工厂声明同一内容类型时抛出
     */
    public HttpContentParserManager(Charset defaultCharset, List<HttpContentParserFactory> parserFactories,
                                    ResourceProvider resourceProvider) {
        this.defaultCharset = Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        Objects.requireNonNull(parserFactories, "parserFactories can not be null");
        Objects.requireNonNull(resourceProvider, "resourceProvider can not be null");

        Map<String, HttpContentParserFactory> registered = new HashMap<>();
        for (HttpContentParserFactory factory : parserFactories) {
            for (ContentType type : factory.contentTypes()) {
                String mimeType = normalize(type.getMimeType());
                if (registered.putIfAbsent(mimeType, factory) != null) {
                    throw new IllegalArgumentException("duplicate parser factory for content type " + mimeType);
                }
            }
        }
        this.parserFactories = registered;
        // 注册校验通过后统一注入资源：按传入顺序，每个工厂恰调用一次
        for (HttpContentParserFactory factory : parserFactories) {
            factory.init(resourceProvider);
        }
    }

    /**
     * 按请求头声明的内容类型创建本次请求的解析器。
     *
     * @param head 请求头，不能为 {@code null}；路由只看请求头声明的类型
     * @return 命中工厂产出的解析器；未声明类型或无工厂承接时返回 {@link VoidContentParser#INSTANCE}，
     *         恒不为 {@code null}
     * @throws NullPointerException 当 {@code head} 为 {@code null} 时抛出
     */
    public HttpContentParser newParser(HttpRequest head) {
        Objects.requireNonNull(head, "head can not be null");
        String mimeType = HttpRequestHelper.getContentType(head);
        if (mimeType != null) {
            HttpContentParserFactory factory = parserFactories.get(normalize(mimeType));
            if (factory != null) {
                return factory.newParser(head, defaultCharset);
            }
        }
        return VoidContentParser.INSTANCE;
    }

    /**
     * 归一化 MIME 类型：转小写，作为路由键与注册冲突判定口径，与内容层的
     * 大小写不敏感类型比较同口径。
     */
    private static String normalize(String mimeType) {
        return mimeType.toLowerCase(Locale.ROOT);
    }
}