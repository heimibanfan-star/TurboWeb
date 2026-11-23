package top.turboweb.client.declarative.result;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.HttpResponseMessage;
import top.turboweb.http.core.message.Headers;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.serializer.JacksonJsonSerializer;

import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 默认返回值处理器的用例：按方法声明返回类型的五族承接（消息本体、字节数组、
 * 文本解码、JSON 反序列化、void 空返回）、空响应体的承接差异、
 * 响应字符集的声明优先与缺省回落、null 入参拒绝。
 */
class DefaultReturnValueHandlerTest {

    /** 头名常量：与生产代码的承接依据同名，取值经消息头实体写入 */
    private static final String CONTENT_TYPE = "Content-Type";

    private final DefaultReturnValueHandler handler =
            new DefaultReturnValueHandler(new JacksonJsonSerializer());

    /**
     * 夹具用实体：JSON 反序列化承接的载体，属性名固定，序列化形态可预期。
     */
    static class UserBean {
        private String name;
        private Integer age;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public Integer getAge() {
            return age;
        }

        public void setAge(Integer age) {
            this.age = age;
        }
    }

    /**
     * 夹具方法声明：按方法名反射取 Method，其声明返回类型即承接依据。
     */
    interface SampleMethods {
        void asVoid();

        ByteResponseMessage asByteResponseMessage();

        HttpResponseMessage<byte[]> asResponseMessage();

        byte[] asBytes();

        String asText();

        UserBean asBean();
    }

    /**
     * 按方法名取夹具方法。
     */
    private static Method method(String name) throws NoSuchMethodException {
        return SampleMethods.class.getDeclaredMethod(name);
    }

    /**
     * 建立携带响应体与可选 Content-Type 头取值的响应消息。
     */
    private static ByteResponseMessage message(byte[] body, String contentType) {
        ByteResponseMessage message = new ByteResponseMessage(StatusLine.of(200), body);
        if (contentType != null) {
            message.headers().set(CONTENT_TYPE, contentType);
        }
        return message;
    }

    @Test
    @DisplayName("构造时序列化器为null被拒绝")
    void nullSerializerIsRejected() {
        assertThrows(NullPointerException.class, () -> new DefaultReturnValueHandler(null));
    }

    @Test
    @DisplayName("handle入参message或method为null被拒绝")
    void nullHandleInputsAreRejected() throws Exception {
        ByteResponseMessage message = message(new byte[]{1}, null);

        assertThrows(NullPointerException.class, () -> handler.handle(null, method("asText")));
        assertThrows(NullPointerException.class, () -> handler.handle(message, null));
    }

    @Test
    @DisplayName("返回类型为void时返回null")
    void voidReturnTypeReturnsNull() throws Exception {
        Object result = handler.handle(message("anything".getBytes(StandardCharsets.UTF_8), null), method("asVoid"));

        assertNull(result);
    }

    @Test
    @DisplayName("返回类型为响应消息类型时返回消息本体")
    void messageReturnTypeReturnsMessageItself() throws Exception {
        ByteResponseMessage message = message(new byte[]{1, 2}, null);

        assertSame(message, handler.handle(message, method("asByteResponseMessage")));
        assertSame(message, handler.handle(message, method("asResponseMessage")));
    }

    @Test
    @DisplayName("返回类型为byte数组时返回响应体数组")
    void byteArrayReturnTypeReturnsBody() throws Exception {
        byte[] body = {1, 2, 3};

        assertSame(body, handler.handle(message(body, null), method("asBytes")));
    }

    @Test
    @DisplayName("响应体为空时文本与其余类型返回null，byte数组仍原样返回空数组")
    void emptyBodyIsHandledByReturnType() throws Exception {
        ByteResponseMessage empty = message(new byte[0], null);

        assertNull(handler.handle(empty, method("asText")));
        assertNull(handler.handle(empty, method("asBean")));
        assertArrayEquals(new byte[0], (byte[]) handler.handle(empty, method("asBytes")));
    }

    @Test
    @DisplayName("返回类型为String且未声明Content-Type时按UTF-8解码响应体")
    void stringReturnTypeDecodesWithUtf8WhenNoContentType() throws Exception {
        byte[] body = "响应体".getBytes(StandardCharsets.UTF_8);

        assertEquals("响应体", handler.handle(message(body, null), method("asText")));
    }

    @Test
    @DisplayName("返回类型为String时按Content-Type声明的字符集解码响应体")
    void stringReturnTypeDecodesWithDeclaredCharset() throws Exception {
        byte[] body = "响应体".getBytes("GBK");

        assertEquals("响应体",
                handler.handle(message(body, "text/plain; charset=GBK"), method("asText")));
    }

    @Test
    @DisplayName("Content-Type未声明charset时按UTF-8解码响应体")
    void stringReturnTypeFallsBackToUtf8WithoutCharsetParameter() throws Exception {
        byte[] body = "响应体".getBytes(StandardCharsets.UTF_8);

        assertEquals("响应体",
                handler.handle(message(body, "text/plain"), method("asText")));
    }

    @Test
    @DisplayName("Content-Type为空白取值时按UTF-8解码响应体")
    void stringReturnTypeFallsBackToUtf8OnBlankContentType() throws Exception {
        byte[] body = "响应体".getBytes(StandardCharsets.UTF_8);

        assertEquals("响应体",
                handler.handle(message(body, "   "), method("asText")));
    }

    @Test
    @DisplayName("其余返回类型按解码文本以JSON反序列化承接")
    void otherReturnTypesAreDeserializedAsJson() throws Exception {
        byte[] body = "{\"name\":\"tom\",\"age\":18}".getBytes(StandardCharsets.UTF_8);

        Object result = handler.handle(message(body, "application/json"), method("asBean"));

        UserBean bean = (UserBean) result;
        assertEquals("tom", bean.getName());
        assertEquals(18, bean.getAge());
    }

    @Test
    @DisplayName("responseCharset声明charset时取声明值，未声明或不可解析时回落UTF-8")
    void responseCharsetPrefersDeclarationAndFallsBackToUtf8() {
        assertEquals(Charset.forName("GBK"),
                DefaultReturnValueHandler.responseCharset(message(new byte[0], "application/json; charset=GBK")));
        assertEquals(StandardCharsets.UTF_8,
                DefaultReturnValueHandler.responseCharset(message(new byte[0], "application/json")));
        assertEquals(StandardCharsets.UTF_8,
                DefaultReturnValueHandler.responseCharset(message(new byte[0], null)));
        assertEquals(StandardCharsets.UTF_8,
                DefaultReturnValueHandler.responseCharset(message(new byte[0], "   ")));
        assertEquals(StandardCharsets.UTF_8,
                DefaultReturnValueHandler.responseCharset(message(new byte[0], " ; charset=GBK")));
    }

    @Test
    @DisplayName("responseCharset入参message为null被拒绝")
    void responseCharsetRejectsNullMessage() {
        assertThrows(NullPointerException.class,
                () -> DefaultReturnValueHandler.responseCharset(null));
    }
}
