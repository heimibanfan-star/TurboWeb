package top.turboweb.http.orchestrator;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 跨域（CORS）不可变配置：集中持有允许的来源、方法、请求头、可暴露响应头、
 * 是否允许携带凭证与预检缓存时长。
 * <p>
 * 经 {@link #builder()} 装配、{@link Builder#build()} 一次性产出：字段全部 final、
 * 无修改入口，列表属性以不可变列表防御拷贝——构建之后外部列表再变更不影响产物。
 * </p>
 * <p>
 * 通配语义：来源、方法、请求头、可暴露响应头列表中的通配项 * 匹配任意对应值，
 * 由 {@link #isAnyOrigin()} 等判定与 {@link #isAllowedOrigin(String)} 匹配提供，
 * 供 CORS 响应环节消费；响应头的写出形态由消费方决定，本类只存值。
 * </p>
 * <p>
 * 允许携带凭证时，来源与可暴露响应头不得配置通配项：Fetch 规范不承认 * 与凭证的组合，
 * 浏览器会把 * 当作字面值，该组合只会静默失效；构建期直接拒收。
 * </p>
 */
public class HttpCorsConfig {

    /** 通配项：匹配任意对应值。 */
    private static final String WILDCARD = "*";

    /** 方法名与头名的合法形态：RFC 9110 token 字符集，含通配项星号。 */
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

    private final List<String> allowedOrigins;
    private final List<String> allowedMethods;
    private final List<String> allowedHeaders;
    private final List<String> exposedHeaders;
    private final boolean allowCredentials;
    private final int maxAge;

    /**
     * 由建造者装配产物，配置对象对外不提供公有构造入口。
     *
     * @param builder 已收集完属性值的建造者
     */
    private HttpCorsConfig(Builder builder) {
        this.allowedOrigins = builder.allowedOrigins;
        this.allowedMethods = builder.allowedMethods;
        this.allowedHeaders = builder.allowedHeaders;
        this.exposedHeaders = builder.exposedHeaders;
        this.allowCredentials = builder.allowCredentials;
        this.maxAge = builder.maxAge;
    }

    /**
     * 判定取值是否为 RFC 9110 定义的方法名或头名 token。
     * 供配置期校验与预检请求回显共用，两处字符集保持一致。
     *
     * @param value 待判定取值
     * @return 合法 token 返回 true；null 或含非法字符返回 false
     */
    static boolean isToken(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    /**
     * 创建建造者，各属性从默认值起步。
     *
     * @return 新建造者
     */
    public static Builder builder() {
        return new Builder();
    }

    /** 允许的跨域来源列表（不可变）。 */
    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    /** 允许的跨域请求方法列表（不可变）。 */
    public List<String> getAllowedMethods() {
        return allowedMethods;
    }

    /** 允许的请求头列表（不可变）。 */
    public List<String> getAllowedHeaders() {
        return allowedHeaders;
    }

    /** 可暴露给浏览器的响应头列表（不可变）。 */
    public List<String> getExposedHeaders() {
        return exposedHeaders;
    }

    /** 是否允许携带凭证。 */
    public boolean isAllowCredentials() {
        return allowCredentials;
    }

    /** 预检请求缓存时间（秒）。 */
    public int getMaxAge() {
        return maxAge;
    }

    /** 来源列表是否含通配项（默认配置即为通配）。 */
    public boolean isAnyOrigin() {
        return allowedOrigins.contains(WILDCARD);
    }

    /** 方法列表是否含通配项。 */
    public boolean isAnyMethod() {
        return allowedMethods.contains(WILDCARD);
    }

    /** 请求头列表是否含通配项。 */
    public boolean isAnyHeader() {
        return allowedHeaders.contains(WILDCARD);
    }

    /**
     * 判定请求来源是否允许：通配项放行任意非空来源，否则要求与来源列表精确相等。
     *
     * @param origin 请求头 Origin 的值，可以为 null
     * @return 是否允许；origin 为 null 时返回 false
     */
    public boolean isAllowedOrigin(String origin) {
        return origin != null && (isAnyOrigin() || allowedOrigins.contains(origin));
    }

    /**
     * {@link HttpCorsConfig} 的建造者：每个属性一个流式配置方法，
     * 重复配置以最后一次为准，未配置者取默认值；
     * 列表属性在配置时即转不可变拷贝（同时拒收 null 列表与 null 元素；
     * 方法、请求头与暴露头另拒收非 token 取值），与调用方传入的列表隔离。
     * {@link #build()} 可多次调用，产物互不影响。
     */
    public static class Builder {

        private List<String> allowedOrigins = List.of(WILDCARD);
        private List<String> allowedMethods = List.of("GET", "POST", "PUT", "DELETE");
        private List<String> allowedHeaders = List.of(WILDCARD);
        private List<String> exposedHeaders = List.of("Content-Disposition");
        private boolean allowCredentials = false;
        private int maxAge = 3600;

        /** 设置允许的跨域源。 */
        public Builder allowedOrigins(List<String> allowedOrigins) {
            this.allowedOrigins = List.copyOf(Objects.requireNonNull(allowedOrigins, "allowedOrigins must not be null"));
            return this;
        }

        /**
         * 设置允许的跨域请求方法：取值须为合法 token，非法取值在配置期即拒收。
         *
         * @param allowedMethods 方法名列表，不能为 null
         * @throws IllegalArgumentException 列表含非 token 取值
         */
        public Builder allowedMethods(List<String> allowedMethods) {
            this.allowedMethods = copyOfTokens(allowedMethods, "allowedMethods");
            return this;
        }

        /**
         * 设置允许的请求头：取值须为合法 token，非法取值在配置期即拒收。
         *
         * @param allowedHeaders 请求头名列表，不能为 null
         * @throws IllegalArgumentException 列表含非 token 取值
         */
        public Builder allowedHeaders(List<String> allowedHeaders) {
            this.allowedHeaders = copyOfTokens(allowedHeaders, "allowedHeaders");
            return this;
        }

        /**
         * 设置可暴露的响应头：取值须为合法 token，非法取值在配置期即拒收。
         *
         * @param exposedHeaders 响应头名列表，不能为 null
         * @throws IllegalArgumentException 列表含非 token 取值
         */
        public Builder exposedHeaders(List<String> exposedHeaders) {
            this.exposedHeaders = copyOfTokens(exposedHeaders, "exposedHeaders");
            return this;
        }

        /** 设置是否允许携带凭证。 */
        public Builder allowCredentials(boolean allowCredentials) {
            this.allowCredentials = allowCredentials;
            return this;
        }

        /** 设置预检请求缓存时间（秒）。 */
        public Builder maxAge(int maxAge) {
            this.maxAge = maxAge;
            return this;
        }

        /**
         * 拷贝列表并校验每个取值均为合法 token：方法名与头名写出时以逗号 join 进响应头，
         * 非 token 取值（含空白、控制字符与 CR/LF）会在写出时被拒，故在配置期即拒收。
         *
         * @param values    取值列表，不能为 null
         * @param attribute 属性名，用于拒收消息
         * @return 不可变拷贝
         * @throws IllegalArgumentException 列表含非 token 取值
         */
        private static List<String> copyOfTokens(List<String> values, String attribute) {
            List<String> copy = List.copyOf(Objects.requireNonNull(values, attribute + " must not be null"));
            for (String value : copy) {
                if (!isToken(value)) {
                    throw new IllegalArgumentException(attribute + " contains an invalid token: " + value);
                }
            }
            return copy;
        }

        /**
         * 产出不可变配置对象：校验缓存时长非负，以及凭证模式与通配项的组合合法性。
         *
         * @return 以当前收集值装配的新配置
         * @throws IllegalArgumentException 缓存时长为负，或开启凭证时来源、可暴露响应头含通配项
         */
        public HttpCorsConfig build() {
            if (maxAge < 0) {
                throw new IllegalArgumentException("maxAge must be >= 0");
            }
            if (allowCredentials) {
                if (allowedOrigins.contains(WILDCARD)) {
                    throw new IllegalArgumentException(
                            "allowedOrigins must not contain * when allowCredentials is true");
                }
                if (exposedHeaders.contains(WILDCARD)) {
                    throw new IllegalArgumentException(
                            "exposedHeaders must not contain * when allowCredentials is true");
                }
            }
            return new HttpCorsConfig(this);
        }
    }
}
