package top.turboweb.client.helper;

import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.ByteResponseMessage;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 响应字符集解析工具：按响应头声明的内容类型解析响应体解码字符集，
 * 供客户端各响应解码路径共用同一取用规则。
 *
 * <p>解析口径：响应头声明的内容类型携带字符集时取该字符集；未声明内容类型、
 * 内容类型为空白或字符集不可解析时按 UTF-8。</p>
 */
public final class ResponseCharsetHelper {

    private static final String CONTENT_TYPE = "Content-Type";

    private ResponseCharsetHelper() {
    }

    /**
     * 解析响应字符集：响应头声明的内容类型携带字符集时取该字符集，
     * 未声明内容类型、内容类型为空白或字符集不可解析时按 UTF-8。
     *
     * @param message 响应消息，不能为 {@code null}
     * @return 响应体解码字符集
     * @throws NullPointerException 当 {@code message} 为 {@code null} 时抛出
     */
    public static Charset responseCharset(ByteResponseMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        String contentType = message.headers().get(CONTENT_TYPE);
        if (contentType != null) {
            ContentType parsed = ContentType.parse(contentType);
            if (parsed != null && parsed.getCharset() != null) {
                return parsed.getCharset();
            }
        }
        return StandardCharsets.UTF_8;
    }
}
