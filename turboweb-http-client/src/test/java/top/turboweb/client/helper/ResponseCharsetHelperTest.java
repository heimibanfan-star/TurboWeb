package top.turboweb.client.helper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.message.StatusLine;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 响应字符集解析工具的用例：响应头声明的字符集优先，
 * 未声明内容类型、内容类型空白或字符集不可解析时回落 UTF-8，null 入参拒绝。
 */
class ResponseCharsetHelperTest {

    private static final String CONTENT_TYPE = "Content-Type";

    /**
     * 建立携带可选 Content-Type 头取值的响应消息，响应体不参与字符集解析。
     */
    private static ByteResponseMessage message(String contentType) {
        ByteResponseMessage message = new ByteResponseMessage(StatusLine.of(200), new byte[0]);
        if (contentType != null) {
            message.headers().set(CONTENT_TYPE, contentType);
        }
        return message;
    }

    @Test
    @DisplayName("响应头声明字符集时取声明值")
    void declaredCharsetWins() {
        assertEquals(Charset.forName("GBK"),
                ResponseCharsetHelper.responseCharset(message("application/json; charset=GBK")));
    }

    @Test
    @DisplayName("Content-Type未声明字符集时按UTF-8")
    void missingCharsetParameterFallsBackToUtf8() {
        assertEquals(StandardCharsets.UTF_8,
                ResponseCharsetHelper.responseCharset(message("application/json")));
    }

    @Test
    @DisplayName("未声明Content-Type时按UTF-8")
    void absentContentTypeFallsBackToUtf8() {
        assertEquals(StandardCharsets.UTF_8,
                ResponseCharsetHelper.responseCharset(message(null)));
    }

    @Test
    @DisplayName("Content-Type为空白或不可解析时按UTF-8")
    void blankOrInvalidContentTypeFallsBackToUtf8() {
        assertEquals(StandardCharsets.UTF_8,
                ResponseCharsetHelper.responseCharset(message("   ")));
        assertEquals(StandardCharsets.UTF_8,
                ResponseCharsetHelper.responseCharset(message(" ; charset=GBK")));
    }

    @Test
    @DisplayName("响应消息为null时拒绝")
    void nullMessageRejected() {
        assertThrows(NullPointerException.class,
                () -> ResponseCharsetHelper.responseCharset(null));
    }
}
