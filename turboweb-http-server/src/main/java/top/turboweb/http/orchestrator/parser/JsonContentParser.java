package top.turboweb.http.orchestrator.parser;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import reactor.core.publisher.Flux;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;

import java.nio.charset.Charset;
import java.util.Objects;
import java.util.Set;

/**
 * JSON 内容解析器：承接 {@code application/json} 请求体，解析产出 JSON 字符串。
 * Content-Type 必须 JSON，空白请求体补 {@code {}}，非空体去首尾空白后必须为
 * 花括号包裹的 JSON 对象，否则抛出 {@link RequestParseException}。
 */
public class JsonContentParser implements HttpContentParser {

    /**
     * {@inheritDoc}
     */
    @Override
    public Set<ContentType> contentTypes() {
        return Set.of(ContentType.APPLICATION_JSON);
    }

    /**
     * 解析 JSON 请求体为字符串：请求体分块在本调用内取尽后一次解码，
     * 跨分块的多字节字符按完整字节序列解码，不因分块边界截断。
     *
     * @param head           JSON 请求头，不能为空；Content-Type 非 JSON 时拒绝
     * @param body           JSON 请求体分块流，不能为空；请求体无效时拒绝
     * @param defaultCharset 请求头未声明 charset 时的缺省解码编码，不能为空
     * @return 去空白、空体已补 {@code {}} 的 JSON 请求体字符串
     * @throws NullPointerException  当任一参数为 {@code null} 时抛出
     * @throws RequestParseException 当 Content-Type 不是 {@code application/json}，
     *                               或请求体不是花括号包裹的 JSON 对象时抛出
     */
    @Override
    public Object parse(HttpRequest head, Flux<ByteBuf> body, Charset defaultCharset) {
        Objects.requireNonNull(head, "head can not be null");
        Objects.requireNonNull(body, "body can not be null");
        Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        String mimeType = HttpRequestHelper.getContentType(head);
        if (!HttpHeaderValues.APPLICATION_JSON.contentEqualsIgnoreCase(mimeType)) {
            throw new RequestParseException("contentType is not application/json", StatusLine.UNSUPPORTED_MEDIA_TYPE);
        }
        String text = new String(HttpBodyConsumer.readAll(body),
                HttpRequestHelper.getRequestCharset(head, defaultCharset));
        if (text.isBlank()) {
            return "{}";
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            throw new RequestParseException("The request body is not a valid json", StatusLine.BAD_REQUEST);
        }
        return trimmed;
    }
}
