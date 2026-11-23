package top.turboweb.client.declarative.result;

import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.HttpResponseMessage;
import top.turboweb.serializer.JsonSerializer;

import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 默认返回值处理器：按方法声明返回类型承接响应消息。
 *
 * <p>承接口径：返回类型为响应消息类型时直接返回响应消息本体；
 * 为 {@code byte[]} 时返回响应体数据部分；为 {@code String} 时按响应
 * 字符集（响应头声明的内容类型携带字符集时取该字符集，否则 UTF-8）
 * 解码响应体；其余类型按同一解码后的文本以 JSON 序列化器反序列化，
 * 返回类型为 {@code void} 或响应体为空时返回 {@code null}。</p>
 */
public class DefaultReturnValueHandler implements ReturnValueHandler {

    private static final String CONTENT_TYPE = "Content-Type";

    private final JsonSerializer jsonSerializer;

    /**
     * 以 JSON 序列化器建立处理器，承接其余返回类型的响应体反序列化。
     *
     * @param jsonSerializer JSON 序列化器，不能为 {@code null}
     * @throws NullPointerException 当 {@code jsonSerializer} 为 {@code null} 时抛出
     */
    public DefaultReturnValueHandler(JsonSerializer jsonSerializer) {
        this.jsonSerializer = Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
    }

    /**
     * 按方法声明返回类型承接响应消息，口径见类说明。
     *
     * @param message 响应消息，不能为 {@code null}
     * @param method  声明式接口的被调方法，不能为 {@code null}
     * @return 按返回类型承接出的返回值
     * @throws NullPointerException 当 {@code message} 或 {@code method} 为 {@code null} 时抛出
     */
    @Override
    public Object handle(ByteResponseMessage message, Method method) {
        Objects.requireNonNull(message, "message must not be null");
        Objects.requireNonNull(method, "method must not be null");
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class) {
            return null;
        }
        if (HttpResponseMessage.class.isAssignableFrom(returnType)) {
            return message;
        }
        byte[] body = message.content();
        if (returnType == byte[].class) {
            return body;
        }
        if (body == null || body.length == 0) {
            return null;
        }
        String text = new String(body, responseCharset(message));
        if (returnType == String.class) {
            return text;
        }
        return jsonSerializer.jsonToBean(text, returnType);
    }

    /**
     * 解析响应字符集：响应头声明的内容类型携带字符集时取该字符集，
     * 未声明内容类型或解析不出字符集时按 UTF-8 处理。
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
