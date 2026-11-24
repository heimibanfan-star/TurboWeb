package top.turboweb.client.rest.assembler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.rest.options.FormRequestOptions;
import top.turboweb.client.rest.options.JsonRequestOptions;
import top.turboweb.client.rest.options.RequestOptions;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.HttpRequestMethod;
import top.turboweb.http.core.message.HttpRequestMessage;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.serializer.JacksonJsonSerializer;
import top.turboweb.serializer.JsonSerializer;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * JSON 装配器用例：请求体对象交 JSON 序列化器转为文本，再按选项字符集渲染为字节数组，
 * Content-Type 随体写入且 charset 参数与体字节同源派生；字符集缺省 UTF-8、可经选项改写，
 * 改写后体字节与头参数联动变更；序列化器仅以请求体对象引用被调用，其异常原样透传；
 * 选项声明 Content-Type 时拒绝；仅接受 JSON 请求选项；入参非空校验；
 * 查询参数并入与请求头并入经基类通用步骤承接。
 */
class JsonContentRequestAssemblerTest {

    private static final Charset GBK = Charset.forName("GBK");

    private final JsonContentRequestAssembler assembler = new JsonContentRequestAssembler();

    private final JsonSerializer jsonSerializer = new JacksonJsonSerializer();

    private HttpRequestMessage<?> assemble(JsonRequestOptions options) {
        return assemble(options, jsonSerializer);
    }

    private HttpRequestMessage<?> assemble(JsonRequestOptions options, JsonSerializer serializer) {
        return assembler.assemble(new RequestTarget("/j"), HttpRequestMethod.POST, options, serializer);
    }

    private static byte[] bodyBytes(HttpRequestMessage<?> message) {
        Object content = message.content();
        assertInstanceOf(byte[].class, content);
        return (byte[]) content;
    }

    private static String bodyText(HttpRequestMessage<?> message) {
        return new String(bodyBytes(message), StandardCharsets.UTF_8);
    }

    /**
     * 记录型序列化器：仅实现装配所需的 {@code beanToJson}，登记入参与产出，其余方法拒绝。
     */
    private static final class StubJsonSerializer implements JsonSerializer {

        /** 最近一次序列化收到的对象引用 */
        Object seenBean;
        /** 序列化固定产出 */
        String json = "{\"stub\":1}";
        /** 非空时代替产出抛出该异常 */
        RuntimeException failure;

        @Override
        public String beanToJson(Object bean) {
            seenBean = bean;
            if (failure != null) {
                throw failure;
            }
            return json;
        }

        @Override
        public <T> T mapToBean(Map<String, Object> map, Class<T> beanClass) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<?, ?> beanToMap(Object bean) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T jsonToBean(String json, Class<T> beanClass) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<?, ?> jsonToMap(String json) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> List<T> jsonToList(String json, Class<T> beanClass) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T deepinClone(T bean) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T jsonUpdateBean(String json, T bean) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    @DisplayName("缺省字符集 UTF-8：体为请求体对象序列化的 JSON 字节，头携 charset=UTF-8")
    void defaultCharsetProducesUtf8JsonMessage() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "张三");
        body.put("age", 18);
        HttpRequestMessage<?> message = assemble(new JsonRequestOptions(body));
        assertInstanceOf(ByteRequestMessage.class, message);
        assertEquals("application/json; charset=UTF-8", message.headers().get("Content-Type"));
        assertEquals("{\"name\":\"张三\",\"age\":18}", bodyText(message));
        assertEquals(HttpRequestMethod.POST, message.method());
    }

    @Test
    @DisplayName("字符串请求体按 JSON 字符串字面量序列化，带引号承载")
    void stringBodyIsJsonStringLiteral() {
        assertEquals("\"hi\"", bodyText(assemble(new JsonRequestOptions("hi"))));
    }

    @Test
    @DisplayName("改写字符集后体字节与头 charset 参数联动变更")
    void charsetChangeAppliesToBodyBytesAndHeader() {
        JsonRequestOptions options = new JsonRequestOptions(Map.of("k", "张三")).charset(GBK);
        HttpRequestMessage<?> message = assemble(options);
        assertEquals("application/json; charset=GBK", message.headers().get("Content-Type"));
        assertArrayEquals("{\"k\":\"张三\"}".getBytes(GBK), bodyBytes(message));
    }

    @Test
    @DisplayName("序列化器仅以请求体对象引用被调用，其产出按选项字符集直接成体")
    void serializerReceivesBodyReferenceAndOutputPassesThrough() {
        StubJsonSerializer stub = new StubJsonSerializer();
        Object body = new Object();
        HttpRequestMessage<?> message = assemble(new JsonRequestOptions(body), stub);
        assertSame(body, stub.seenBean);
        assertArrayEquals(stub.json.getBytes(StandardCharsets.UTF_8), bodyBytes(message));
    }

    @Test
    @DisplayName("序列化器抛出的异常原样透传，装配不吞包装")
    void serializerFailurePropagates() {
        StubJsonSerializer stub = new StubJsonSerializer();
        stub.failure = new IllegalStateException("serialize failed");
        assertSame(stub.failure, assertThrows(IllegalStateException.class,
                () -> assemble(new JsonRequestOptions("x"), stub)));
    }

    @Test
    @DisplayName("选项声明 Content-Type 时拒绝，体与类型成对产出")
    void optionsDeclaringContentTypeRejected() {
        assertThrows(IllegalArgumentException.class, () -> assemble(
                new JsonRequestOptions("x").addHeader("content-TYPE", "text/plain")));
        assertThrows(IllegalArgumentException.class, () -> assemble(
                new JsonRequestOptions("x").header("Content-Type", "application/json")));
    }

    @Test
    @DisplayName("仅接受 JSON 请求选项，其余选项类型拒绝")
    @SuppressWarnings({"rawtypes", "unchecked"})
    void rejectsOtherOptionsType() {
        // 泛型签名下错配调用无法通过编译，此处以原始类型构造未检查调用，验证模板的运行期防线
        RequestAssembler loose = assembler;
        assertThrows(IllegalArgumentException.class, () -> loose.assemble(
                new RequestTarget("/j"), HttpRequestMethod.POST, new RequestOptions(), jsonSerializer));
        assertThrows(IllegalArgumentException.class, () -> loose.assemble(
                new RequestTarget("/j"), HttpRequestMethod.POST, new FormRequestOptions(), jsonSerializer));
    }

    @Test
    @DisplayName("任一入参为 null 时拒绝")
    void nullArgumentsRejected() {
        JsonRequestOptions options = new JsonRequestOptions("x");
        RequestTarget target = new RequestTarget("/j");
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
        JsonRequestOptions options = new JsonRequestOptions("x")
                .queryParam("trace", "1")
                .addHeader("X-Token", "t");
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/j?x=1"), HttpRequestMethod.POST, options, jsonSerializer);
        assertEquals("/j?x=1&trace=1", message.requestLine().target().raw());
        assertEquals(List.of("t"), message.headers().values("X-Token"));
        assertEquals(List.of("application/json; charset=UTF-8"), message.headers().values("Content-Type"));
    }

    @Test
    @DisplayName("所关注选项类型为 JSON 请求选项")
    void focusedOptionsClassIsJsonRequestOptions() {
        assertEquals(JsonRequestOptions.class, assembler.focusedOptionsClass());
    }
}
