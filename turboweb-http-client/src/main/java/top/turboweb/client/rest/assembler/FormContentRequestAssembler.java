package top.turboweb.client.rest.assembler;

import top.turboweb.client.rest.options.AbstractRequestOptions;
import top.turboweb.client.rest.options.BinaryField;
import top.turboweb.client.rest.options.Field;
import top.turboweb.client.rest.options.FormRequestOptions;
import top.turboweb.client.rest.options.TextField;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.RequestLine;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JsonSerializer;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * 表单请求体的装配器：所关注选项为表单请求选项，装配产出请求体为字节数组的请求消息，
 * 并随体写入与之配对的 Content-Type 头。
 *
 * <p>字段中不存在二进制字段时按 {@code application/x-www-form-urlencoded} 产出：
 * 字段名与取值逐条按 UTF-8 做 URL 转义（空格记为加号），以 {@code &} 衔接、按添加顺序排列，
 * 同名字段各自保留，无字段时请求体为空字节数组。</p>
 *
 * <p>存在二进制字段时按 {@code multipart/form-data} 产出，全部字段同为部件：文本部件携带
 * {@code text/plain; charset=UTF-8} 与 8bit 传输编码、取值按 UTF-8 原文写入；二进制部件携带
 * 字段文件类型原文与 binary 传输编码、内容按原始字节写入。部件间以 CRLF 衔接的 dash 边界分隔，
 * 消息体以关闭边界收尾；边界串随机生成，每次装配不同。部件头行限定 ASCII 可打印字符集：
 * 字段名含控制字符、DEL 或非 ASCII 时拒绝，引号与反斜杠按 quoted-string 转义承载；
 * 文件类型含同类非法字符时拒绝；未知字段实现类型无对应承载规则，同样拒绝。</p>
 *
 * <p>请求体与其 Content-Type 成对产出，选项自行声明 Content-Type 时无法保证两者一致，装配拒绝。
 * 判空、选项类型校验、查询参数并入与其余请求头并入由基类承载；JSON 序列化器不参与装配。</p>
 */
public class FormContentRequestAssembler extends AbstractRequestAssembler {

    private static final String CONTENT_TYPE = "Content-Type";
    private static final String URL_FORM_CONTENT_TYPE =
            "application/x-www-form-urlencoded; charset=UTF-8";
    private static final String MULTIPART_CONTENT_TYPE_PREFIX = "multipart/form-data; boundary=";
    private static final byte[] CRLF = {'\r', '\n'};

    /**
     * 装配表单请求消息：请求行由请求方式与已并入查询参数的请求目标组成，
     * 请求体按字段构成取 urlencoded 或 multipart 编码，Content-Type 随体写入消息头。
     *
     * @param requestTarget  已并入选项查询参数的请求目标
     * @param method         请求方式
     * @param options        表单请求选项
     * @param jsonSerializer JSON 序列化器，不参与本装配
     * @return 请求体为字节数组的请求消息
     * @throws IllegalArgumentException 当选项声明了 Content-Type，或存在无法承载的字段
     */
    @Override
    protected HttpRequestMessage<?> doAssemble(RequestTarget requestTarget, HttpRequestMethod method,
                                               AbstractRequestOptions<?> options, JsonSerializer jsonSerializer) {
        FormRequestOptions form = (FormRequestOptions) options;
        if (form.headers().get(CONTENT_TYPE) != null) {
            throw new IllegalArgumentException(
                    "options must not declare Content-Type, the form assembler sets it with the body");
        }
        List<Field> fields = form.fields();
        boolean multipart = fields.stream().anyMatch(BinaryField.class::isInstance);
        String boundary = multipart ? nextBoundary() : null;
        byte[] body = multipart ? multipartBody(fields, boundary) : urlencodedBody(fields);
        HttpRequestMessage<byte[]> message =
                new HttpRequestMessage<>(new RequestLine(method, requestTarget), body);
        message.headers().set(CONTENT_TYPE, multipart ? MULTIPART_CONTENT_TYPE_PREFIX + boundary
                : URL_FORM_CONTENT_TYPE);
        return message;
    }

    /**
     * 获取所关注请求选项的 class 对象，为表单请求选项。
     *
     * @return {@link FormRequestOptions} 的类型对象
     */
    @Override
    public Class<? extends AbstractRequestOptions<?>> focusedOptionsClass() {
        return FormRequestOptions.class;
    }

    /**
     * 生成 multipart 边界串：连字符前缀衔接随机数去连字符的十六进制形态，
     * 全部字符取自边界保留字符集且长度不超过协议上限。
     */
    private static String nextBoundary() {
        return "----" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 渲染 urlencoded 请求体：逐字段按 {@code 名=值} 形态输出，名与值按 UTF-8 URL 转义，
     * 字段间以 {@code &} 衔接；非文本字段无 urlencoded 承载规则，拒绝。
     */
    private static byte[] urlencodedBody(List<Field> fields) {
        StringBuilder body = new StringBuilder();
        for (Field field : fields) {
            if (!(field instanceof TextField text)) {
                throw unsupported(field);
            }
            if (!body.isEmpty()) {
                body.append('&');
            }
            body.append(encodeFormToken(text.name())).append('=').append(encodeFormToken(text.value()));
        }
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 渲染 multipart 请求体：字段按添加顺序逐条成部件，部件头行与取值间以空行分隔，
     * 部件体尾随 CRLF 供下一 dash 边界衔接，末尾输出关闭边界与 CRLF。
     */
    private static byte[] multipartBody(List<Field> fields, String boundary) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Field field : fields) {
            String name = field.name();
            requireHeaderSafe(name, "form field name");
            writeAsciiLine(out, "--" + boundary);
            writeAsciiLine(out, "Content-Disposition: form-data; name=\"" + escapeQuoted(name) + "\"");
            if (field instanceof TextField text) {
                writeAsciiLine(out, "Content-Type: text/plain; charset=UTF-8");
                writeAsciiLine(out, "Content-Transfer-Encoding: 8bit");
                writeAsciiLine(out, "");
                out.writeBytes(text.value().getBytes(StandardCharsets.UTF_8));
            } else if (field instanceof BinaryField binary) {
                requireHeaderSafe(binary.fileType(), "file type");
                writeAsciiLine(out, "Content-Type: " + binary.fileType());
                writeAsciiLine(out, "Content-Transfer-Encoding: binary");
                writeAsciiLine(out, "");
                out.writeBytes(binary.bytes());
            } else {
                throw unsupported(field);
            }
            writeAsciiLine(out, "");
        }
        writeAsciiLine(out, "--" + boundary + "--");
        return out.toByteArray();
    }

    /**
     * 按表单口径转义名与值：走 URL 百分号编码，空格记为加号。
     */
    private static String encodeFormToken(String raw) {
        return URLEncoder.encode(raw, StandardCharsets.UTF_8);
    }

    /**
     * 转义 quoted-string 内的特殊字符：反斜杠与双引号各以反斜杠引导。
     */
    private static String escapeQuoted(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 校验将写入部件头行的取值仅含 ASCII 可打印字符（空格至波浪号），
     * 控制字符（含 CR、LF）、DEL 与非 ASCII 一律拒绝，防止头行截断与非法字符入线。
     */
    private static void requireHeaderSafe(String value, String what) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < ' ' || c > '~') {
                throw new IllegalArgumentException(
                        "multipart " + what + " must consist of ASCII printable characters: " + value);
            }
        }
    }

    /**
     * 写出一行头字段或边界：行尾追加 CRLF。
     */
    private static void writeAsciiLine(ByteArrayOutputStream out, String line) {
        out.writeBytes(line.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(CRLF);
    }

    /**
     * 构造未知字段类型的拒绝异常。
     */
    private static IllegalArgumentException unsupported(Field field) {
        return new IllegalArgumentException(
                "unsupported form field type: " + field.getClass().getName());
    }
}
