package top.turboweb.client.rest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.serializer.JacksonJsonSerializer;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 客户端结果的用例：原始消息与字节的透出、文本解码的字符集优先级
 * （传入字符集、响应头声明、UTF-8 回落）、JSON 反序列化、
 * 空响应体的承接差异与 null 入参拒绝。
 */
class ClientResultTest {

    private static final String CONTENT_TYPE = "Content-Type";
    private static final Charset GBK = Charset.forName("GBK");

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
     * 建立携带响应体与可选 Content-Type 头取值的响应消息。
     */
    private static ByteResponseMessage message(byte[] body, String contentType) {
        ByteResponseMessage message = new ByteResponseMessage(StatusLine.of(200), body);
        if (contentType != null) {
            message.headers().set(CONTENT_TYPE, contentType);
        }
        return message;
    }

    /**
     * 以指定响应消息建立客户端结果，序列化器取默认实现。
     */
    private static ClientResult result(ByteResponseMessage message) {
        return new ClientResult(message, new JacksonJsonSerializer());
    }

    @Test
    @DisplayName("构造时响应消息或序列化器为null被拒绝")
    void constructorRejectsNullInputs() {
        assertThrows(NullPointerException.class,
                () -> new ClientResult(null, new JacksonJsonSerializer()));
        assertThrows(NullPointerException.class,
                () -> new ClientResult(message(new byte[0], null), null));
    }

    @Test
    @DisplayName("response原样返回持有的响应消息")
    void responseReturnsHeldMessage() {
        ByteResponseMessage message = message(new byte[]{1, 2}, null);

        assertSame(message, result(message).response());
    }

    @Test
    @DisplayName("bytes原样返回响应体字节数组")
    void bytesReturnsBody() {
        byte[] body = {1, 2, 3};

        assertSame(body, result(message(body, null)).bytes());
    }

    @Test
    @DisplayName("string按响应头声明的字符集解码")
    void stringUsesDeclaredCharset() {
        byte[] body = "响应体".getBytes(GBK);

        assertEquals("响应体", result(message(body, "text/plain; charset=GBK")).string());
    }

    @Test
    @DisplayName("string在响应头未声明字符集时按UTF-8解码")
    void stringFallsBackToUtf8() {
        byte[] body = "响应体".getBytes(StandardCharsets.UTF_8);

        assertEquals("响应体", result(message(body, "text/plain")).string());
    }

    @Test
    @DisplayName("string在未声明Content-Type时按UTF-8解码")
    void stringFallsBackToUtf8WithoutContentType() {
        byte[] body = "响应体".getBytes(StandardCharsets.UTF_8);

        assertEquals("响应体", result(message(body, null)).string());
    }

    @Test
    @DisplayName("string传入字符集优先于响应头声明")
    void explicitCharsetWinsOverDeclared() {
        byte[] body = "响应体".getBytes(GBK);

        assertEquals("响应体",
                result(message(body, "text/plain; charset=UTF-8")).string(GBK));
    }

    @Test
    @DisplayName("string传入null字符集时按响应头声明的字符集解码")
    void nullCharsetFallsBackToDeclared() {
        byte[] body = "响应体".getBytes(GBK);

        assertEquals("响应体",
                result(message(body, "text/plain; charset=GBK")).string(null));
    }

    @Test
    @DisplayName("string在空响应体上返回空串")
    void stringOnEmptyBodyReturnsEmpty() {
        assertEquals("", result(message(new byte[0], null)).string());
    }

    @Test
    @DisplayName("json按响应头声明的字符集解码后反序列化")
    void jsonDeserializesWithDeclaredCharset() {
        byte[] body = "{\"name\":\"tom\",\"age\":18}".getBytes(GBK);

        UserBean bean = result(message(body, "application/json; charset=GBK")).json(UserBean.class);

        assertEquals("tom", bean.getName());
        assertEquals(18, bean.getAge());
    }

    @Test
    @DisplayName("json传入字符集优先于响应头声明")
    void jsonExplicitCharsetWinsOverDeclared() {
        byte[] body = "{\"name\":\"tom\"}".getBytes(GBK);

        UserBean bean = result(message(body, "application/json; charset=UTF-8")).json(UserBean.class, GBK);

        assertNotNull(bean);
        assertEquals("tom", bean.getName());
    }

    @Test
    @DisplayName("json传入null字符集时按响应头声明的字符集解码")
    void jsonNullCharsetFallsBackToDeclared() {
        byte[] body = "{\"name\":\"tom\"}".getBytes(GBK);

        UserBean bean = result(message(body, "application/json; charset=GBK")).json(UserBean.class, null);

        assertNotNull(bean);
        assertEquals("tom", bean.getName());
    }

    @Test
    @DisplayName("json在空响应体上返回null")
    void jsonOnEmptyBodyReturnsNull() {
        assertNull(result(message(new byte[0], null)).json(UserBean.class));
    }

    @Test
    @DisplayName("json的返回类型为null被拒绝")
    void jsonRejectsNullType() {
        assertThrows(NullPointerException.class,
                () -> result(message(new byte[0], null)).json(null));
    }
}
