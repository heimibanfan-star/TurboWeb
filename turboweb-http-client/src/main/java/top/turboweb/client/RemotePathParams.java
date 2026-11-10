package top.turboweb.client;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 路径参数：以参数名到取值的映射承载一次远程端口调用的路径参数取值，
 * 建造期一次赋值，构建后不可再修改，建造经 {@link #builder()} 进行。
 *
 * <p>映射在建造时防御性拷贝，外部后续修改不影响实例持有的内容。</p>
 */
public final class RemotePathParams {

    private final Map<String, String> params;

    private RemotePathParams(Map<String, String> params) {
        this.params = params;
    }

    /**
     * 建立建造者。
     *
     * @return 路径参数建造者
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 取参数名对应的取值。
     *
     * @param name 参数名，不能为 {@code null}
     * @return 对应取值；无该参数名时返回 {@code null}
     * @throws NullPointerException 当 {@code name} 为 {@code null} 时抛出
     */
    public String value(String name) {
        Objects.requireNonNull(name, "name must not be null");
        return params.get(name);
    }

    /**
     * 获取全部参数名，按建造顺序排列。
     *
     * @return 参数名集合的不可变视图
     */
    public Set<String> names() {
        return Collections.unmodifiableSet(params.keySet());
    }

    /**
     * 路径参数建造者：条目按建造顺序累积，同名后建条目覆盖先前取值。
     */
    public static final class Builder {

        private final Map<String, String> params = new LinkedHashMap<>();

        private Builder() {
        }

        /**
         * 累积一条路径参数，同名后建条目覆盖先前取值。
         *
         * @param name  参数名，不能为 {@code null}
         * @param value 取值，不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException 当 {@code name} 或 {@code value} 为 {@code null} 时抛出
         */
        public Builder add(String name, String value) {
            Objects.requireNonNull(name, "name must not be null");
            Objects.requireNonNull(value, "value must not be null");
            params.put(name, value);
            return this;
        }

        /**
         * 构建路径参数：条目按累积顺序防御性拷贝入实例，
         * 本建造者此后仍可继续累积并再次构建。
         *
         * @return 构建出的路径参数
         */
        public RemotePathParams build() {
            return new RemotePathParams(Collections.unmodifiableMap(new LinkedHashMap<>(params)));
        }
    }
}
