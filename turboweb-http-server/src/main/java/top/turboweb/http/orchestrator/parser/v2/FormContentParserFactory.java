package top.turboweb.http.orchestrator.parser.v2;

import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.server.ResourceNames;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.util.Objects;
import java.util.Set;

/**
 * 表单内容解析器工厂：承接 {@code application/x-www-form-urlencoded} 与
 * {@code multipart/form-data}，按请求产出带状态的 {@link FormContentParser}。
 *
 * <p>装配期取用任务卸载线程池并持有，供产出的解析器把解码与销毁移出请求体交付线程；
 * 工厂自身不持有请求态，可跨请求共享。</p>
 *
 * <p>磁盘驻留阈值决定上传段与长字段何时落盘：阈值内的数据驻留内存，超出的转临时文件，
 * 由内容对象在请求处理结束时统一回收。</p>
 */
public class FormContentParserFactory implements HttpContentParserFactory {

    /** 本工厂承接的表单类型 */
    private static final Set<ContentType> CONTENT_TYPES =
            Set.of(ContentType.APPLICATION_FORM_URLENCODED, ContentType.MULTIPART_FORM_DATA);

    /** 上传段与长字段转磁盘驻留的字节阈值 */
    private final long minSize;

    /** 装配期取用的任务卸载执行器，承载解析器内部的解码与销毁 */
    private MicroTaskExecutor offloadExecutor;

    /**
     * 以缺省磁盘驻留阈值建立工厂，阈值取 Netty 数据工厂的缺省取值。
     */
    public FormContentParserFactory() {
        this(DefaultHttpDataFactory.MINSIZE);
    }

    /**
     * 以指定磁盘驻留阈值建立工厂。
     *
     * @param minSize 上传段与长字段转磁盘驻留的字节阈值，必须大于 0
     * @throws IllegalArgumentException 当 {@code minSize} 不大于 0 时抛出
     */
    public FormContentParserFactory(long minSize) {
        if (minSize <= 0) {
            throw new IllegalArgumentException("minSize must be greater than 0");
        }
        this.minSize = minSize;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Set<ContentType> contentTypes() {
        return CONTENT_TYPES;
    }

    /**
     * 取用任务卸载线程池：解析器把解码、归档与销毁提交到该执行器执行。
     *
     * @param resourceProvider 资源提供者，不能为 {@code null}
     */
    @Override
    public void init(ResourceProvider resourceProvider) {
        this.offloadExecutor = resourceProvider.getBuiltinResource(
                ResourceNames.TASK_OFFLOAD_THREAD_POOL, MicroTaskExecutor.class);
    }

    /**
     * 为一次表单请求建立解析器：内容类型与解码字符集在解析器构造期判定。
     *
     * @param head           表单请求头，不能为 {@code null}；请求体不从此取
     * @param defaultCharset 请求头未声明 charset 时的缺省解码编码，不能为 {@code null}
     * @return 本次请求独占的表单解析器
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    @Override
    public HttpContentParser newParser(HttpRequest head, Charset defaultCharset) {
        Objects.requireNonNull(head, "head can not be null");
        Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        return new FormContentParser(head, defaultCharset, offloadExecutor, minSize);
    }
}