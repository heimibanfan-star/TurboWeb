package top.turboweb.client.declarative;

import top.turboweb.client.declarative.parameter.PathParams;
import top.turboweb.http.core.message.RequestTarget;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 远程请求目标模式：定型持有远程调用的目标串，目标串为纯路径，
 * 可含路径参数占位段，占位段以 {@code :名称} 书写，
 * 冒号后至下一个斜杠（或路径结尾）为参数名；
 * 冒号后紧跟斜杠或串尾的冒号不视为占位段。
 *
 * <p>建造期以占位段为界将目标串切分为段数组：文字段原样保留，
 * 参数段保留 {@code :名称} 原文，末尾以文字段收尾（可为空串），
 * 无占位段时仅一段文字。{@link #toRequestTarget(PathParams)}
 * 按段等长渲染入新数组：文字段原样填入，参数段替换为对应取值，
 * 取值做百分号转义以保证路径段完整，单段直接返回，多段拼接为整体，
 * 结尾斜杠归一剥离（根路径保持斜杠），渲染结果以请求目标承载。</p>
 */
public final class RequestTargetPattern {

    private final String target;
    private final String[] segments;

    /**
     * 按目标串建立请求目标，并以占位段为界切分目标串为段数组。
     *
     * @param target 目标串，纯路径，可含 {@code :名称} 占位段，不能为 {@code null}
     * @throws NullPointerException     当 {@code target} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当目标串含查询段或片段时抛出
     */
    public RequestTargetPattern(String target) {
        this.target = Objects.requireNonNull(target, "target must not be null");
        if (target.indexOf('?') >= 0 || target.indexOf('#') >= 0) {
            throw new IllegalArgumentException("target must be a pure path: " + target);
        }
        this.segments = splitSegments(target);
    }

    /** 目标串原文，不做任何改写。 */
    public String target() {
        return target;
    }

    /** 是否存在路径参数占位段。 */
    public boolean hasParams() {
        return segments.length > 1;
    }

    /**
     * 按路径参数渲染请求目标：文字段原样填入，参数段替换为对应取值，
     * 取值做百分号转义以保证路径段完整，单段直接返回，多段拼接为整体，
     * 结尾斜杠归一剥离（根路径保持斜杠）。
     *
     * @param params 路径参数，不能为 {@code null}
     * @return 渲染出的请求目标
     * @throws NullPointerException     当 {@code params} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当参数段在路径参数中无对应取值时抛出
     */
    public RequestTarget toRequestTarget(PathParams params) {
        Objects.requireNonNull(params, "params must not be null");
        String rendered = render(params);
        int end = rendered.length();
        while (end > 1 && rendered.charAt(end - 1) == '/') {
            end--;
        }
        return new RequestTarget(rendered.substring(0, end));
    }

    /**
     * 以占位段为界切分目标串为段数组：文字段原样保留，参数段保留冒号与参数名原文，
     * 末尾以文字段收尾（可为空串），无占位段时仅一段文字。
     */
    private static String[] splitSegments(String target) {
        List<String> segments = new ArrayList<>();
        StringBuilder literal = new StringBuilder();
        int index = 0;
        while (index < target.length()) {
            if (target.charAt(index) == ':') {
                int end = index + 1;
                while (end < target.length() && target.charAt(end) != '/') {
                    end++;
                }
                if (end > index + 1) {
                    segments.add(literal.toString());
                    literal.setLength(0);
                    segments.add(target.substring(index, end));
                    index = end;
                    continue;
                }
            }
            literal.append(target.charAt(index));
            index++;
        }
        segments.add(literal.toString());
        return segments.toArray(new String[0]);
    }

    /**
     * 按段等长渲染入新数组：文字段原样填入，参数段按冒号后参数名取对应取值，
     * 取值做百分号转义后填入；单段直接返回，多段拼接为整体。
     */
    private String render(PathParams params) {
        String[] rendered = new String[segments.length];
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (!segment.isEmpty() && segment.charAt(0) == ':') {
                String name = segment.substring(1);
                String value = params.value(name);
                if (value == null) {
                    throw new IllegalArgumentException("missing path param: " + name);
                }
                rendered[i] = encode(value);
            } else {
                rendered[i] = segment;
            }
        }
        if (segments.length == 1) {
            return rendered[0];
        }
        return String.join("", rendered);
    }

    /**
     * 百分号转义取值：按 UTF-8 转义，空格转义为 {@code %20} 以保证路径段语义。
     */
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
