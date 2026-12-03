package top.turboweb.http.orchestrator.parser;

import io.netty.handler.codec.http.FullHttpRequest;
import top.turboweb.http.core.ContentType;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.util.Set;

/**
 * http内容解析器：按请求体类型把请求解析为内容对象，具体内容类型由实现定义。
 *
 * <p>实现类声明自己承接的内容类型集合（一个解析器可覆盖多个类型），
 * 由 {@link HttpContentParserManager} 按请求头声明的类型路由调用。
 */
public interface HttpContentParser {

    /**
     * 声明当前解析器支持的请求体类型。
     *
     * @return 支持的类型集合，至少一个；集合内的 MIME 类型用于路由匹配与注册冲突判定
     */
    Set<ContentType> contentTypes();

    /**
     * 初始化解析器的资源来源。
     * <p>
     * 装配期调用一次，注入资源提供者供实现按需取用系统内置或自定义资源。
     * 默认空实现，只有依赖装配期资源的解析器才需要覆写。
     * </p>
     *
     * @param resourceProvider 资源提供者，只读查询视图，不含释放操作
     */
    default void init(ResourceProvider resourceProvider) {
    }

    /**
     * 解析请求体为内容对象。
     * <p>解析必须在本调用内完全消费请求体：编排流程在请求消息装配完成后立即释放请求对象，
     * 请求体内存随之回收；实现不得持有请求引用、不得在本调用返回后延迟读取请求体。</p>
     *
     * @param request        待解析的请求对象
     * @param defaultCharset 请求头未声明 charset 时的缺省解码编码
     * @return 解析出的内容对象，不为 {@code null}
     */
    Object parse(FullHttpRequest request, Charset defaultCharset);
}
