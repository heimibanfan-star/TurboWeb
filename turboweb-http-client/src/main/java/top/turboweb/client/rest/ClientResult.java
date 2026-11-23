package top.turboweb.client.rest;

import top.turboweb.client.declarative.result.DefaultReturnValueHandler;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.serializer.JsonSerializer;

import java.nio.charset.Charset;
import java.util.Objects;

/**
 * rest 客户端的结果对象：持有引擎返回的响应消息与 JSON 序列化器，
 * 按调用方需要以原始消息、字节数组、文本或 JSON 对象形态取出响应。
 *
 * <p>文本解码的字符集取用优先级：调用方传入的字符集最高；传入 {@code null}
 * 时取响应头声明的内容类型携带的字符集；响应头未声明内容类型或解析不出
 * 字符集时按 UTF-8。JSON 反序列化使用同一字符集规则。</p>
 */
public final class ClientResult {

    private final ByteResponseMessage response;
    private final JsonSerializer jsonSerializer;

    /**
     * 建立结果对象。
     *
     * @param response       引擎返回的响应消息，不能为 {@code null}
     * @param jsonSerializer JSON 序列化器，承接响应体的 JSON 反序列化，不能为 {@code null}
     * @throws NullPointerException 当 {@code response} 或 {@code jsonSerializer} 为 {@code null} 时抛出
     */
    public ClientResult(ByteResponseMessage response, JsonSerializer jsonSerializer) {
        this.response = Objects.requireNonNull(response, "response must not be null");
        this.jsonSerializer = Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
    }

    /**
     * 返回引擎的响应消息本体：状态行、响应头与响应体均保持原样。
     *
     * @return 响应消息
     */
    public ByteResponseMessage response() {
        return response;
    }

    /**
     * 返回响应体字节数组，按消息持有的内容原样返回。
     *
     * @return 响应体字节数组
     */
    public byte[] bytes() {
        return response.content();
    }

    /**
     * 将响应体解码为字符串，字符集取响应头声明值，未声明时按 UTF-8。
     *
     * @return 解码后的响应体文本
     */
    public String string() {
        return string(null);
    }

    /**
     * 将响应体解码为字符串：传入字符集优先于响应头声明，
     * 传入 {@code null} 时取响应头声明值，未声明时按 UTF-8。
     *
     * @param charset 解码字符集，可为 {@code null}
     * @return 解码后的响应体文本
     */
    public String string(Charset charset) {
        byte[] body = Objects.requireNonNull(response.content(), "response content must not be null");
        return new String(body, decodeCharset(charset));
    }

    /**
     * 将响应体按同一字符集规则解码后反序列化为 JSON 对象，响应体为空时返回 {@code null}。
     *
     * @param type 目标类型，不能为 {@code null}
     * @param <T>  目标类型
     * @return 反序列化出的对象；响应体为空时为 {@code null}
     * @throws NullPointerException 当 {@code type} 为 {@code null} 时抛出
     */
    public <T> T json(Class<T> type) {
        return json(type, null);
    }

    /**
     * 将响应体按给定字符集解码后反序列化为 JSON 对象：传入字符集优先于响应头声明，
     * 传入 {@code null} 时取响应头声明值，未声明时按 UTF-8；响应体为空时返回 {@code null}。
     *
     * @param type    目标类型，不能为 {@code null}
     * @param charset 解码字符集，可为 {@code null}
     * @param <T>     目标类型
     * @return 反序列化出的对象；响应体为空时为 {@code null}
     * @throws NullPointerException 当 {@code type} 为 {@code null} 时抛出
     */
    public <T> T json(Class<T> type, Charset charset) {
        Objects.requireNonNull(type, "type must not be null");
        byte[] body = Objects.requireNonNull(response.content(), "response content must not be null");
        if (body.length == 0) {
            return null;
        }
        return jsonSerializer.jsonToBean(new String(body, decodeCharset(charset)), type);
    }

    /**
     * 解析解码字符集：传入字符集优先，缺位时取响应头声明值，未声明时按 UTF-8。
     */
    private Charset decodeCharset(Charset charset) {
        return charset != null ? charset : DefaultReturnValueHandler.responseCharset(response);
    }
}
