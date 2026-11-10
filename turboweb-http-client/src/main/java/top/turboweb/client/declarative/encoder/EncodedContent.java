package top.turboweb.client.declarative.encoder;

import top.turboweb.http.core.ContentType;

import java.util.Objects;

/**
 * 请求体内容编码结果：定型持有编码字节与内容类型，二者由编码器在同一次编码中
 * 产出，内容类型携带实际使用的编码字符集，与编码字节同源。
 *
 * <p>本类型只承载结果不执行编码，每次编码调用产出新实例。</p>
 */
public record EncodedContent(byte[] body, ContentType contentType) {

    /**
     * 建立编码结果。
     *
     * @throws NullPointerException 当 {@code body} 或 {@code contentType} 为 {@code null} 时抛出
     */
    public EncodedContent {
        Objects.requireNonNull(body, "body must not be null");
        Objects.requireNonNull(contentType, "contentType must not be null");
    }
}
