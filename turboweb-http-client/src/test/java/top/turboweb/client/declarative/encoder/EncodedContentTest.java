package top.turboweb.client.declarative.encoder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.ContentType;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * 请求体内容编码结果的用例：定型持有编码字节与内容类型、null 分量拒绝。
 */
class EncodedContentTest {

    @Test
    @DisplayName("定型持有编码字节与内容类型")
    void holdsBodyAndContentType() {
        byte[] body = new byte[]{1, 2, 3};
        EncodedContent content = new EncodedContent(body, ContentType.APPLICATION_JSON);

        assertArrayEquals(body, content.body());
        assertSame(ContentType.APPLICATION_JSON, content.contentType());
    }

    @Test
    @DisplayName("编码字节或内容类型为null时被拒绝")
    void nullComponentsAreRejected() {
        assertThrows(NullPointerException.class, () -> new EncodedContent(null, ContentType.APPLICATION_JSON));
        assertThrows(NullPointerException.class, () -> new EncodedContent(new byte[0], null));
    }
}
