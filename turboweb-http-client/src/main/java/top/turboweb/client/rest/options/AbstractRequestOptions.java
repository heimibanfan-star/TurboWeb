package top.turboweb.client.rest.options;

import top.turboweb.http.core.message.Headers;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 请求选项的基类：承载一次客户端调用中除请求体之外的查询参数与请求头，
 * 链式累积，供发送侧装配请求消息时取用。默认实现为 {@link RequestOptions}。
 *
 * <p>查询参数以参数名到单值的映射承载，按添加顺序排列，同名参数后写覆盖先写；
 * 取值保存原文，转义由发送侧渲染查询串时进行。请求头以 {@link Headers} 承载，
 * 头名大小写不敏感，同名多值按添加顺序排列。</p>
 *
 * <p>链式方法直接作用于本实例，并返回本实例的自类型 {@code B}；子类须以自身类型作为实参
 * （如 {@code class MyOptions extends AbstractRequestOptions<MyOptions>}），链式调用即返回子类类型。
 * 子类派生下级子类时，自类型不再跟随下级子类。读取查询参数与请求头返回快照：
 * 查询参数映射为不可变视图，请求头为深拷贝副本，外部改动均不回写本实例。</p>
 *
 * @param <B> 自类型实参，须为本类的子类，且与其自身类型一致
 */
public abstract class AbstractRequestOptions<B extends AbstractRequestOptions<B>> {

    /**
     * 查询参数：参数名到取值原文的映射，按添加顺序排列
     */
    private final Map<String, String> queryParams = new LinkedHashMap<>();

    /**
     * 请求头容器：头名大小写不敏感，同名多值保持顺序
     */
    private final Headers headers = new Headers();

    /**
     * 建立无任何查询参数与请求头的空选项。
     */
    protected AbstractRequestOptions() {
    }

    /**
     * 添加一条查询参数：同名参数以本次取值为准，条目顺序按参数名首次添加的位置。
     *
     * @param name  参数名，不能为 {@code null}
     * @param value 取值原文，不能为 {@code null}
     * @return 本实例，类型为自类型实参 {@code B}
     * @throws NullPointerException 当 {@code name} 或 {@code value} 为 {@code null} 时抛出
     */
    public B queryParam(String name, String value) {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(value, "value must not be null");
        queryParams.put(name, value);
        return self();
    }

    /**
     * 批量添加查询参数：逐条按 {@link #queryParam(String, String)} 的口径并入，
     * 同名参数以本批取值为准，全部条目通过校验后才写入。
     *
     * @param params 参数名到取值原文的映射，不能为 {@code null}
     * @return 本实例，类型为自类型实参 {@code B}
     * @throws NullPointerException 当 {@code params}、参数名或取值为 {@code null} 时抛出
     */
    public B queryParams(Map<String, String> params) {
        Objects.requireNonNull(params, "params must not be null");
        for (Map.Entry<String, String> entry : params.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "name must not be null");
            Objects.requireNonNull(entry.getValue(), "value must not be null");
        }
        queryParams.putAll(params);
        return self();
    }

    /**
     * 设置请求头的全部取值：覆盖同名头（大小写不敏感）的全部既有取值，
     * 头名按本次入参原文记录；取值为空数组时仅删除同名头。
     *
     * @param name   头名，不能为 {@code null}
     * @param values 取值原文，数组与其元素均不能为 {@code null}，可为空数组
     * @return 本实例，类型为自类型实参 {@code B}
     * @throws NullPointerException 当 {@code name}、{@code values} 或任一元素为 {@code null} 时抛出
     */
    public B header(String name, String... values) {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(values, "values must not be null");
        requireNonNullElements(values);
        headers.remove(name);
        for (String value : values) {
            headers.add(name, value);
        }
        return self();
    }

    /**
     * 追加请求头取值：同名头（大小写不敏感）已存在时并入既有条目并保持头名首现原文，
     * 不存在时按本次入参原文新建条目；取值为空数组时不产生任何头条目。
     *
     * @param name   头名，不能为 {@code null}
     * @param values 取值原文，数组与其元素均不能为 {@code null}，可为空数组
     * @return 本实例，类型为自类型实参 {@code B}
     * @throws NullPointerException 当 {@code name}、{@code values} 或任一元素为 {@code null} 时抛出
     */
    public B addHeader(String name, String... values) {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(values, "values must not be null");
        requireNonNullElements(values);
        for (String value : values) {
            headers.add(name, value);
        }
        return self();
    }

    /**
     * 获取查询参数快照：参数名到取值原文的映射，按添加顺序排列。
     * 返回的映射为不可变视图，后续写入不在快照中可见。
     *
     * @return 查询参数快照
     */
    public Map<String, String> queryParams() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(queryParams));
    }

    /**
     * 获取请求头快照：深拷贝的 {@link Headers}，与内部容器互不影响。
     *
     * @return 请求头快照
     */
    public Headers headers() {
        return new Headers(headers);
    }

    /**
     * 以自类型实参呈现本实例，供本类与子类的链式方法返回。
     *
     * @return 本实例
     */
    @SuppressWarnings("unchecked")
    protected B self() {
        return (B) this;
    }

    /**
     * 校验取值数组的元素均非 {@code null}，全部通过后才允许写入。
     */
    private static void requireNonNullElements(String[] values) {
        for (String value : values) {
            Objects.requireNonNull(value, "value must not be null");
        }
    }
}
