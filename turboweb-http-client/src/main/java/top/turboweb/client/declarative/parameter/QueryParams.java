package top.turboweb.client.declarative.parameter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 查询参数：以参数名到取值列表的映射承载一次远程端口调用的查询参数取值，
 * 建造期一次赋值，构建后不可再修改，建造经 {@link #builder()} 进行。
 *
 * <p>同名参数可累积多个取值，取值按累积顺序排列；映射与内层取值列表
 * 在建造时防御性拷贝，外部后续修改不影响实例持有的内容。</p>
 */
public final class QueryParams {

    private final Map<String, List<String>> params;

    private QueryParams(Map<String, List<String>> params) {
        this.params = params;
    }

    /**
     * 建立建造者。
     *
     * @return 查询参数建造者
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 取参数名对应的全部取值，按累积顺序排列。
     *
     * @param name 参数名，不能为 {@code null}
     * @return 取值列表的不可变视图；无该参数名时返回空列表
     * @throws NullPointerException 当 {@code name} 为 {@code null} 时抛出
     */
    public List<String> values(String name) {
        Objects.requireNonNull(name, "name must not be null");
        List<String> values = params.get(name);
        return values == null ? List.of() : values;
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
     * 查询参数建造者：条目按建造顺序累积，同名取值并入取值列表尾部。
     */
    public static final class Builder {

        private final Map<String, List<String>> params = new LinkedHashMap<>();

        private Builder() {
        }

        /**
         * 累积一条查询参数，同名取值并入取值列表尾部。
         *
         * @param name  参数名，不能为 {@code null}
         * @param value 取值，不能为 {@code null}
         * @return 本建造者
         * @throws NullPointerException 当 {@code name} 或 {@code value} 为 {@code null} 时抛出
         */
        public Builder add(String name, String value) {
            Objects.requireNonNull(name, "name must not be null");
            Objects.requireNonNull(value, "value must not be null");
            params.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            return this;
        }

        /**
         * 构建查询参数：条目按累积顺序防御性拷贝入实例，内层取值列表一并拷贝，
         * 本建造者此后仍可继续累积并再次构建。
         *
         * @return 构建出的查询参数
         */
        public QueryParams build() {
            Map<String, List<String>> copied = new LinkedHashMap<>();
            params.forEach((name, values) -> copied.put(name, Collections.unmodifiableList(new ArrayList<>(values))));
            return new QueryParams(Collections.unmodifiableMap(copied));
        }
    }
}
