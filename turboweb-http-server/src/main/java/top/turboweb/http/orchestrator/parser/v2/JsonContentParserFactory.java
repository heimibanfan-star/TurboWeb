package top.turboweb.http.orchestrator.parser.v2;

import io.netty.handler.codec.http.HttpRequest;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.util.Objects;
import java.util.Set;

/**
 * JSON 内容解析器工厂：承接 {@code application/json}，按请求产出带状态的 {@link JsonContentParser}。
 *
 * <p>装配期取用任务卸载线程池并持有，供产出的解析器把全体积的拼接、解码与校验
 * 移出请求体交付线程；工厂自身不持有请求态，可跨请求共享。</p>
 */
public class JsonContentParserFactory implements HttpContentParserFactory {

    /** 本工厂承接的 JSON 类型 */
    private static final Set<ContentType> CONTENT_TYPES = Set.of(ContentType.APPLICATION_JSON);

    /** 装配期取用的任务卸载执行器，承载解析器内部的解码与校验 */
    private MicroTaskExecutor offloadExecutor;

    /**
     * {@inheritDoc}
     */
    @Override
    public Set<ContentType> contentTypes() {
        return CONTENT_TYPES;
    }

    /**
     * 取用任务卸载线程池：解析器把拼接、解码与校验提交到该执行器执行。
     *
     * @param resourceProvider 资源提供者，不能为 {@code null}
     */
    @Override
    public void init(ResourceProvider resourceProvider) {
        this.offloadExecutor = resourceProvider.getBuiltinResource(
                ResourceNames.TASK_OFFLOAD_THREAD_POOL, MicroTaskExecutor.class);
    }

    /**
     * 为一次 JSON 请求建立解析器：内容类型校验与解码字符集在解析器构造期判定。
     *
     * @param head           JSON 请求头，不能为 {@code null}；请求体不从此取
     * @param defaultCharset 请求头未声明 charset 时的缺省解码编码，不能为 {@code null}
     * @return 本次请求独占的 JSON 解析器
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    @Override
    public HttpContentParser newParser(HttpRequest head, Charset defaultCharset) {
        Objects.requireNonNull(head, "head can not be null");
        Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        return new JsonContentParser(head, defaultCharset, offloadExecutor);
    }
}