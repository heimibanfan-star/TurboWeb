package top.turboweb.http.orchestrator.parser.v2;

import io.netty.handler.codec.http.HttpRequest;
import top.turboweb.http.core.ContentType;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.util.Set;

/**
 * http内容解析器工厂：声明承接的内容类型，并按请求产出带状态的解析器实例。
 *
 * <p>工厂装配期注册一次、跨请求共享，实现须线程安全；解析器每请求新建、单请求独占，
 * 请求间的收集状态由解析器实例各自持有，工厂自身不得持有请求态。
 * 由 {@link HttpContentParserManager} 按请求头声明的类型路由到工厂。
 */
public interface HttpContentParserFactory {

    /**
     * 声明当前工厂承接的请求体类型。
     *
     * @return 支持的类型集合，至少一个；集合内的 MIME 类型用于路由匹配与注册冲突判定
     */
    Set<ContentType> contentTypes();

    /**
     * 初始化工厂的资源来源。
     * <p>
     * 装配期调用一次，注入资源提供者供实现按需取用系统内置或自定义资源，
     * 并持有供后续创建的解析器取用。默认空实现，只有依赖装配期资源的工厂才需要覆写。
     * </p>
     *
     * @param resourceProvider 资源提供者，只读查询视图，不含释放操作
     */
    default void init(ResourceProvider resourceProvider) {
    }

    /**
     * 为一次请求创建解析器实例。
     * <p>请求头供类型判定与编码判定取用；头消息可能自带请求体（整块请求作为头到达），
     * 实现不得读它，请求体一律经 {@link HttpContentParser#offer} 交付。</p>
     *
     * @param head           请求头，不为 {@code null}；请求体不从此取
     * @param defaultCharset 请求头未声明 charset 时的缺省解码编码，不为 {@code null}
     * @return 本次请求独占的解析器实例，不为 {@code null}
     */
    HttpContentParser newParser(HttpRequest head, Charset defaultCharset);
}