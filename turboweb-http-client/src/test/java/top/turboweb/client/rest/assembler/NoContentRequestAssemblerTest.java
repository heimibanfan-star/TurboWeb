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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 无请求体装配器用例：产出内容为空字节数组的字节请求消息，请求行承载入参的请求方式与请求目标；
 * 无选项查询参数时目标原文原样保留，有参数时经 URIBuilder 重建查询串：同名参数以选项取值覆盖
 * 并追加于查询尾部，新增参数按选项添加顺序追加，参数名与取值按百分号转义渲染；选项请求头逐项并入消息；
 * 仅接受默认请求选项，其余选项类型拒绝；入参非空校验；所关注选项类型为默认请求选项。
 */
class NoContentRequestAssemblerTest {

    private final NoContentRequestAssembler assembler = new NoContentRequestAssembler();

    private final JsonSerializer jsonSerializer = new JacksonJsonSerializer();

    @Test
    @DisplayName("产出空字节的字节请求消息，请求行承载入参")
    void assemblesEmptyByteMessageWithRequestLine() {
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/api/users"), HttpRequestMethod.GET, new RequestOptions(), jsonSerializer);
        ByteRequestMessage byteMessage = assertInstanceOf(ByteRequestMessage.class, message);
        assertArrayEquals(new byte[0], byteMessage.content());
        assertEquals(HttpRequestMethod.GET, message.method());
        assertEquals(HttpRequestMethod.GET, message.requestLine().method());
    }

    @Test
    @DisplayName("无选项查询参数时目标原文原样保留")
    void targetRawUntouchedWithoutOptionsParams() {
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/api/users?page=1"), HttpRequestMethod.GET, new RequestOptions(), jsonSerializer);
        assertEquals("/api/users?page=1", message.requestLine().target().raw());
    }

    @Test
    @DisplayName("选项查询参数并入目标，新增参数排在既有参数之后")
    void optionsParamsAppendedToTargetQuery() {
        RequestOptions options = new RequestOptions().queryParam("size", "20");
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/api/users?page=1"), HttpRequestMethod.GET, options, jsonSerializer);
        RequestTarget target = message.requestLine().target();
        assertEquals("/api/users?page=1&size=20", target.raw());
        assertEquals(Map.of("page", List.of("1"), "size", List.of("20")), target.queryParams());
        assertEquals("/api/users", target.path());
    }

    @Test
    @DisplayName("选项同名参数覆盖目标取值并追加于查询尾部")
    void optionsParamsOverrideSameName() {
        RequestOptions options = new RequestOptions().queryParam("page", "2");
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/api/users?page=1&size=10"), HttpRequestMethod.GET, options, jsonSerializer);
        RequestTarget target = message.requestLine().target();
        assertEquals("/api/users?size=10&page=2", target.raw());
        assertEquals(List.of("2"), target.queryParams().get("page"));
    }

    @Test
    @DisplayName("目标原文不合 URI 语法且带选项参数时拒绝，无选项参数时不解析原样保留")
    void unparseableTargetRawRejectedOnlyWhenParamsPresent() {
        RequestOptions options = new RequestOptions().queryParam("x", "1");
        assertThrows(IllegalArgumentException.class, () -> assembler.assemble(
                new RequestTarget("/a b"), HttpRequestMethod.GET, options, jsonSerializer));
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/a b"), HttpRequestMethod.GET, new RequestOptions(), jsonSerializer);
        assertEquals("/a b", message.requestLine().target().raw());
    }

    @Test
    @DisplayName("查询参数名与取值按百分号转义渲染")
    void optionsParamsPercentEncoded() {
        RequestOptions options = new RequestOptions().queryParam("keyword", "a b&c");
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/search"), HttpRequestMethod.GET, options, jsonSerializer);
        RequestTarget target = message.requestLine().target();
        assertEquals("/search?keyword=a%20b%26c", target.raw());
        assertEquals(List.of("a b&c"), target.queryParams().get("keyword"));
    }

    @Test
    @DisplayName("选项请求头逐项并入消息")
    void optionsHeadersMergedIntoMessage() {
        RequestOptions options = new RequestOptions().addHeader("X-A", "1").addHeader("X-A", "2");
        HttpRequestMessage<?> message = assembler.assemble(
                new RequestTarget("/p"), HttpRequestMethod.POST, options, jsonSerializer);
        assertEquals(List.of("1", "2"), message.headers().values("X-A"));
        assertEquals("1", message.headers().get("x-a"));
    }

    @Test
    @DisplayName("仅接受默认请求选项，其余选项类型拒绝")
    @SuppressWarnings({"rawtypes", "unchecked"})
    void rejectsOtherOptionsType() {
        // 泛型签名下错配调用无法通过编译，此处以原始类型构造未检查调用，验证模板的运行期防线
        RequestAssembler loose = assembler;
        JsonRequestOptions jsonOptions = new JsonRequestOptions("body");
        FormRequestOptions formOptions = new FormRequestOptions();
        assertThrows(IllegalArgumentException.class, () -> loose.assemble(
                new RequestTarget("/p"), HttpRequestMethod.GET, jsonOptions, jsonSerializer));
        assertThrows(IllegalArgumentException.class, () -> loose.assemble(
                new RequestTarget("/p"), HttpRequestMethod.GET, formOptions, jsonSerializer));
    }

    @Test
    @DisplayName("任一入参为 null 时拒绝")
    void nullArgumentsRejected() {
        RequestOptions options = new RequestOptions();
        RequestTarget target = new RequestTarget("/p");
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(null, HttpRequestMethod.GET, options, jsonSerializer));
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(target, null, options, jsonSerializer));
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(target, HttpRequestMethod.GET, null, jsonSerializer));
        assertThrows(NullPointerException.class,
                () -> assembler.assemble(target, HttpRequestMethod.GET, options, null));
    }

    @Test
    @DisplayName("所关注选项类型为默认请求选项")
    void focusedOptionsClassIsRequestOptions() {
        assertEquals(RequestOptions.class, assembler.focusedOptionsClass());
    }
}
