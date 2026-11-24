package top.turboweb.client.rest.assembler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.rest.options.Field;
import top.turboweb.client.rest.options.FormRequestOptions;
import top.turboweb.client.rest.options.JsonRequestOptions;
import top.turboweb.client.rest.options.RequestOptions;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.serializer.JsonSerializer;

import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表单装配器用例：纯文本字段产出 application/x-www-form-urlencoded 消息，字段名与取值按 UTF-8
 * 做 URL 转义并按添加顺序以 & 衔接，同名重复保留；存在二进制字段时产出 multipart/form-data 消息，
 * 边界串随机并声明于 Content-Type，文本部件携 text/plain; charset=UTF-8 与 8bit 传输编码、
 * 二进制部件携文件类型与 binary 传输编码，行分隔一律 CRLF 并以关闭边界收尾；
 * 多部件下字段名转义引号与反斜杠、控制字符与非 ASCII 拒绝，fileType 控制字符拒绝，
 * 未知字段实现类型拒绝；选项声明 Content-Type 时拒绝；查询参数并入与请求头并入经基类通用步骤承接。
 */
class FormContentRequestAssemblerTest {

    /** 合法的 multipart/form-data 头值形态：边界串非空且无行分隔 */
    private static final Pattern BOUNDARY_HEADER =
            Pattern.compile("^multipart/form-data; boundary=([^\\r\\n]+)$");

    private final FormContentRequestAssembler assembler = new FormContentRequestAssembler();

    private final JsonSerializer jsonSerializer = new JacksonJsonSerializer();

    private HttpRequestMessage<?> assemble(FormRequestOptions options) {
        return assembler.assemble(new RequestTarget("/f"), HttpRequestMethod.POST, options, jsonSerializer);
    }

    private static byte[] bodyBytes(HttpRequestMessage<?> message) {
        Object content = message.content();
        assertInstanceOf(byte[].class, content);
        return (byte[]) content;
    }

    private static String bodyText(HttpRequestMessage<?> message) {
        return new String(bodyBytes(message), StandardCharsets.UTF_8);
    }

    private static String boundaryOf(HttpRequestMessage<?> message) {
        Matcher matcher = BOUNDARY_HEADER.matcher(message.headers().get("Content-Type"));
        assertTrue(matcher.matches(), "not a multipart content type: " + message.headers().get("Content-Type"));
        return matcher.group(1);
    }

    private static byte[] concat(byte[]... segments) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] segment : segments) {
            out.writeBytes(segment);
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("纯文本字段产出 urlencoded 消息，体按名等值形式承载")
    void textFieldOnlyProducesUrlencodedMessage() {
        FormRequestOptions options = new FormRequestOptions().text("a", "1").text("b", "2");
        HttpRequestMessage<?> message = assemble(options);
        assertInstanceOf(ByteRequestMessage.class, message);
        assertEquals("application/x-www-form-urlencoded; charset=UTF-8", message.headers().get("Content-Type"));
        assertEquals("a=1&b=2", bodyText(message));
        assertEquals(HttpRequestMethod.POST, message.method());
    }

    @Test
    @DisplayName("urlencoded 同名字段与顺序保留")
    void urlencodedKeepsOrderAndDuplicates() {
        FormRequestOptions options = new FormRequestOptions()
                .text("a", "1").text("b", "2").text("a", "3");
        assertEquals("a=1&b=2&a=3", bodyText(assemble(options)));
    }

    @Test
    @DisplayName("urlencoded 按表单转义口径：空格为加号、保留字符与中文百分号转义")
    void urlencodedEscapesFormCharacters() {
        FormRequestOptions options = new FormRequestOptions()
                .text("q", "a b&c=d").text("n", "张三");
        String body = bodyText(assemble(options));
        assertEquals("q=a+b%26c%3Dd&n=%E5%BC%A0%E4%B8%89", body);
        assertEquals("q=a b&c=d", URLDecoder.decode("q=a+b%26c%3Dd", StandardCharsets.UTF_8));
        assertEquals("张三", URLDecoder.decode("%E5%BC%A0%E4%B8%89", StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("无字段时产出空体的 urlencoded 消息")
    void emptyFieldsProduceEmptyUrlencodedBody() {
        HttpRequestMessage<?> message = assemble(new FormRequestOptions());
        assertEquals("application/x-www-form-urlencoded; charset=UTF-8", message.headers().get("Content-Type"));
        assertArrayEquals(new byte[0], bodyBytes(message));
    }

    @Test
    @DisplayName("存在二进制字段时产出 multipart 消息，文本与二进制字段同为部件")
    void binaryFieldSwitchesToMultipart() {
        FormRequestOptions options = new FormRequestOptions()
                .text("note", "hello")
                .binary("file", new byte[]{1, 2, 3}, "image/png");
        HttpRequestMessage<?> message = assemble(options);
        String boundary = boundaryOf(message);
        String wire = bodyText(message);
        assertTrue(wire.startsWith("--" + boundary + "\r\n"), "body must start with dash-boundary");
        assertTrue(wire.contains("name=\"note\""), "text field must appear as part");
        assertTrue(wire.contains("Content-Type: text/plain; charset=UTF-8"));
        assertTrue(wire.contains("name=\"file\""), "binary field must appear as part");
        assertTrue(wire.contains("Content-Type: image/png"));
        assertTrue(wire.contains("Content-Transfer-Encoding: binary"));
        assertTrue(wire.endsWith("\r\n--" + boundary + "--\r\n"), "body must end with close-delimiter");
    }

    @Test
    @DisplayName("multipart 消息逐字节钉住线格式（含体内置换行与高位字节的二进制）")
    void multipartWireFormatPinnedByteExact() {
        byte[] payload = {0x00, 0x0D, 0x0A, (byte) 0xFF, 'A'};
        FormRequestOptions options = new FormRequestOptions()
                .text("note", "hello")
                .binary("file", payload, "image/png");
        HttpRequestMessage<?> message = assemble(options);
        String boundary = boundaryOf(message);
        byte[] expected = concat(
                ("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"note\"\r\n"
                        + "Content-Type: text/plain; charset=UTF-8\r\n"
                        + "Content-Transfer-Encoding: 8bit\r\n"
                        + "\r\n"
                        + "hello\r\n"
                        + "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"\r\n"
                        + "Content-Type: image/png\r\n"
                        + "Content-Transfer-Encoding: binary\r\n"
                        + "\r\n").getBytes(StandardCharsets.UTF_8),
                payload,
                ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(expected, bodyBytes(message));
    }

    @Test
    @DisplayName("边界串合 RFC 2046 字符集与长度约束，且每次装配不同")
    void boundaryIsValidAndRandom() {
        HttpRequestMessage<?> first = assemble(new FormRequestOptions()
                .binary("f", new byte[]{1}, "application/octet-stream"));
        HttpRequestMessage<?> second = assemble(new FormRequestOptions()
                .binary("f", new byte[]{1}, "application/octet-stream"));
        String boundary = boundaryOf(first);
        assertTrue(boundary.length() <= 70, "boundary must not exceed 70 characters");
        assertTrue(Pattern.matches("^[A-Za-z0-9'()+_,\\-/:=?]+", boundary),
                "boundary must consist of bchars: " + boundary);
        assertNotEquals(boundary, boundaryOf(second));
    }

    @Test
    @DisplayName("multipart 文本取值按 UTF-8 原文直通部件体")
    void multipartTextValuePassesThroughAsUtf8() {
        // 取值可携非 ASCII，字段名须 ASCII——部件头行按 RFC 7578 限定字符集
        FormRequestOptions options = new FormRequestOptions()
                .text("note", "张三")
                .binary("f", new byte[]{1}, "application/octet-stream");
        HttpRequestMessage<?> message = assemble(options);
        String boundary = boundaryOf(message);
        assertTrue(bodyText(message).contains("\r\n\r\n张三\r\n--" + boundary),
                "text value must be carried raw in utf-8 between blank line and next delimiter");
    }

    @Test
    @DisplayName("multipart 字段名按 quoted-string 转义引号与反斜杠")
    void multipartEscapesFieldNameInQuotedString() {
        FormRequestOptions options = new FormRequestOptions()
                .text("a\"b\\c", "v")
                .binary("f", new byte[]{1}, "application/octet-stream");
        assertTrue(bodyText(assemble(options)).contains("name=\"a\\\"b\\\\c\""));
    }

    @Test
    @DisplayName("multipart 字段名含控制字符或非 ASCII 时拒绝，纯文本场景同名正常")
    void multipartRejectsIllegalFieldNames() {
        FormRequestOptions controlName = new FormRequestOptions()
                .text("bad\r\nname", "v")
                .binary("f", new byte[]{1}, "application/octet-stream");
        assertThrows(IllegalArgumentException.class, () -> assemble(controlName));
        FormRequestOptions nonAsciiName = new FormRequestOptions()
                .text("参数", "v")
                .binary("f", new byte[]{1}, "application/octet-stream");
        assertThrows(IllegalArgumentException.class, () -> assemble(nonAsciiName));
        // 纯文本场景无此限制：非 ASCII 字段名按百分号转义承载
        assertEquals("%E5%8F%82%E6%95%B0=v", bodyText(assemble(
                new FormRequestOptions().text("参数", "v"))));
    }

    @Test
    @DisplayName("multipart 文件类型含控制字符时拒绝")
    void multipartRejectsIllegalFileType() {
        FormRequestOptions options = new FormRequestOptions()
                .binary("f", new byte[]{1}, "image/png\r\nX-Injected: 1");
        assertThrows(IllegalArgumentException.class, () -> assemble(options));
    }

    @Test
    @DisplayName("未知字段实现类型拒绝")
    void unknownFieldTypeRejected() {
        Field foreign = () -> "x";
        assertThrows(IllegalArgumentException.class,
                () -> assemble(new FormRequestOptions().addField(foreign)));
        assertThrows(IllegalArgumentException.class,
                () -> assemble(new FormRequestOptions()
                        .binary("f", new byte[]{1}, "application/octet-stream")
                        .addField(foreign)));
    }

    @Test
    @DisplayName("选项声明 Content-Type 时拒绝，体与类型成对产出")
    void optionsDeclaringContentTypeRejected() {
        assertThrows(IllegalArgumentException.class, () -> assemble(
                new FormRequestOptions().text("a", "1").addHeader("content-TYPE", "text/plain")));
        assertThrows(IllegalArgumentException.class, () -> assemble(
                new FormRequestOptions().binary("f", new byte[]{1}, "image/png")
                        .header("Content-Type", "application/octet-stream")));
    }

    @Test
    @DisplayName("仅接受表单请求选项，其余选项类型拒绝")
    @SuppressWarnings({"rawtypes", "unchecked"})
    void rejectsOtherOptionsType() {
        // 泛型签名下错配调用无法通过编译，此处以原始类型构造未检查调用，验证模板的运行期防线
        RequestAssembler loose = assembler;
        assertThrows(IllegalArgumentException.class, () -> loose.assemble(
                new RequestTarget("/f"), HttpRequestMethod.POST, new RequestOptions(), jsonSerializer));
        assertThrows(IllegalArgumentException.class, () -> loose.assemble(
                new RequestTarget("/f"), HttpRequestMethod.POST, new JsonRequestOptions("body"), jsonSerializer));
    }

    @Test
    @DisplayName("任一入参为 null 时拒绝")
    void nullArgumentsRejected() {
        FormRequestOptions options = new FormRequestOptions();
        RequestTarget target = new RequestTarget("/f");
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(null, HttpRequestMethod.POST, options, jsonSerializer));
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(target, null, options, jsonSerializer));
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(target, HttpRequestMethod.POST, null, jsonSerializer));
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(target, HttpRequestMethod.POST, options, null));
    }

    @Test
    @DisplayName("基类通用步骤承接：查询参数并入目标，请求头并入且 Content-Type 单值")
    void baseMergeStepsApply() {
        FormRequestOptions options = new FormRequestOptions()
                .text("a", "1")
                .queryParam("trace", "1")
                .addHeader("X-Token", "t");
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/f?x=1"), HttpRequestMethod.POST, options, jsonSerializer);
        assertEquals("/f?x=1&trace=1", message.requestLine().target().raw());
        assertEquals(List.of("t"), message.headers().values("X-Token"));
        assertEquals(List.of("application/x-www-form-urlencoded; charset=UTF-8"),
                message.headers().values("Content-Type"));
    }

    @Test
    @DisplayName("所关注选项类型为表单请求选项")
    void focusedOptionsClassIsFormRequestOptions() {
        assertEquals(FormRequestOptions.class, assembler.focusedOptionsClass());
    }
}
