package top.turboweb.client.declarative;

import top.turboweb.http.core.message.Headers;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 请求头合并器：持有随请求附带的公共头，将请求侧头与公共头合并为一份全新的头容器。
 * <p>请求侧头以头名到多值的 {@code Map<String, String[]>} 传入，避免请求路径上的额外容器构建。
 * 合并规则：请求侧已声明的头名以请求侧取值整体替代公共头取值（头名大小写不敏感），
 * 请求侧未声明的头名沿用公共头取值；合并不改动公共头与请求侧原映射。</p>
 */
public final class RequestHeaderMerger {

    /** 公共头容器，建造时构建一次，与外部入参脱钩 */
    private final Headers commonHeaders;

    /**
     * 建立携带公共头的合并器：公共头按入参映射构建一次，逐组拷贝，构建后与源映射互不影响。
     *
     * @param commonHeaders 公共头映射，映射与取值数组均不能为 {@code null}
     * @throws NullPointerException 当 {@code commonHeaders} 或其中条目为 {@code null} 时抛出
     */
    public RequestHeaderMerger(Map<String, String[]> commonHeaders) {
        Objects.requireNonNull(commonHeaders, "commonHeaders must not be null");
        Headers copied = new Headers();
        for (Map.Entry<String, String[]> entry : commonHeaders.entrySet()) {
            String name = Objects.requireNonNull(entry.getKey(), "common header name must not be null");
            String[] values = Objects.requireNonNull(entry.getValue(), "common header values must not be null");
            for (String value : values) {
                copied.add(name, value);
            }
        }
        this.commonHeaders = copied;
    }

    /**
     * 合并请求侧头与公共头：请求侧已声明的头名（大小写不敏感）整体替代公共头取值，
     * 请求侧未声明的头名沿用公共头取值。
     * <p>每次合并只构建一个头容器，公共头容器与请求侧原映射均不被改动，合并器可重复使用。</p>
     *
     * @param headers 请求侧头映射，为 {@code null} 时按无请求侧头处理；条目不能为 {@code null}
     * @return 合并后的新头容器
     * @throws NullPointerException 当 {@code headers} 中条目为 {@code null} 时抛出
     */
    public Headers merge(Map<String, String[]> headers) {
        Headers merged = new Headers(commonHeaders);
        apply(merged, headers);
        return merged;
    }

    /**
     * 按优先级由低到高合并两层请求侧头：较低优先级一层的头先并入，较高优先级
     * 一层的同名头（大小写不敏感）整体替代较低优先级取值，未重名的头沿较低
     * 优先级取值；两层均未声明的头名沿用公共头取值。较高优先级一层的同名头
     * 取值数组为空时，该头不带任何取值。
     * <p>每次合并只构建一个头容器，公共头容器与两层原映射均不被改动，合并器可重复使用。</p>
     *
     * @param lowerPriority  较低优先级请求侧头映射，为 {@code null} 时按无该层处理；条目不能为 {@code null}
     * @param higherPriority 较高优先级请求侧头映射，为 {@code null} 时按无该层处理；条目不能为 {@code null}
     * @return 合并后的新头容器
     * @throws NullPointerException 当映射中条目为 {@code null} 时抛出
     */
    public Headers merge(Map<String, String[]> lowerPriority, Map<String, String[]> higherPriority) {
        Headers merged = merge(lowerPriority);
        apply(merged, higherPriority);
        return merged;
    }

    /**
     * 把请求侧头并入目标容器：已声明的头名（大小写不敏感）整体替代既有取值，
     * 未声明的头名保持既有取值。
     */
    private static void apply(Headers merged, Map<String, String[]> headers) {
        headers = Optional.ofNullable(headers).orElse(Map.of());
        for (Map.Entry<String, String[]> entry : headers.entrySet()) {
            String name = Objects.requireNonNull(entry.getKey(), "request header name must not be null");
            String[] values = Objects.requireNonNull(entry.getValue(), "request header values must not be null");
            merged.remove(name);
            for (String value : values) {
                merged.add(name, value);
            }
        }
    }
}
