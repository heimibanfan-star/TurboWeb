package top.turboweb.client.rest.options;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 携带 JSON 请求体的请求选项：在基类的查询参数与请求头之上，
 * 定型一份待序列化为 JSON 的请求体，并携带其字符编码。
 *
 * <p>请求体经构造器传入并按引用承载，不在此拷贝，不能为 {@code null}；
 * 编码缺省为 UTF-8，可经 {@link #charset(Charset)} 改写。
 * 链式方法（含继承自基类的查询参数与请求头方法）均返回本类类型。</p>
 */
public class JsonRequestOptions extends AbstractRequestOptions<JsonRequestOptions> {

    /**
     * 请求体：待序列化为 JSON 的对象，按引用承载
     */
    private final Object body;

    /**
     * 编码字符集：请求体序列化后的字节编码，缺省 UTF-8
     */
    private Charset charset = StandardCharsets.UTF_8;

    /**
     * 建立携带指定请求体的选项，编码缺省为 UTF-8。
     *
     * @param body 请求体对象，不能为 {@code null}
     * @throws NullPointerException 当 {@code body} 为 {@code null} 时抛出
     */
    public JsonRequestOptions(Object body) {
        this.body = Objects.requireNonNull(body, "body must not be null");
    }

    /**
     * 获取请求体对象，返回构造器所传入的同一实例。
     *
     * @return 请求体对象
     */
    public Object body() {
        return body;
    }

    /**
     * 获取当前编码字符集。
     *
     * @return 编码字符集
     */
    public Charset charset() {
        return charset;
    }

    /**
     * 设置编码字符集：以本次入参为准，校验通过后才写入。
     *
     * @param charset 编码字符集，不能为 {@code null}
     * @return 本实例，类型为本类
     * @throws NullPointerException 当 {@code charset} 为 {@code null} 时抛出
     */
    public JsonRequestOptions charset(Charset charset) {
        this.charset = Objects.requireNonNull(charset, "charset must not be null");
        return self();
    }
}
