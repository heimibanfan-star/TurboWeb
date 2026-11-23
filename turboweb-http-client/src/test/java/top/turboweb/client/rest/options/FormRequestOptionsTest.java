package top.turboweb.client.rest.options;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 表单请求选项用例：字段按添加顺序收存、同名多字段全部保留；
 * 文本与二进制两个便捷方法按属性构造对应实现类后收存；
 * 字段读取返回与内部脱钩的不可变快照；入参校验在写入之前，
 * 链式方法返回本类类型，基类的查询参数与请求头能力照常可用。
 */
class FormRequestOptionsTest {

    private final FormRequestOptions options = new FormRequestOptions();

    @Test
    @DisplayName("字段按添加顺序收存，链式返回本实例")
    void fieldsStoredInOrderAndChainReturnsSelf() {
        TextField first = new TextField("a", "1");
        BinaryField second = new BinaryField("b", new byte[]{2}, "application/octet-stream");
        FormRequestOptions returned = options.addField(first).addField(second);
        assertSame(options, returned);
        List<Field> fields = options.fields();
        assertEquals(2, fields.size());
        assertSame(first, fields.get(0));
        assertSame(second, fields.get(1));
    }

    @Test
    @DisplayName("同名多字段保留全部条目")
    void sameNameFieldsAllKept() {
        options.addField(new TextField("tag", "a")).addField(new TextField("tag", "b"));
        assertEquals(List.of("tag", "tag"),
                options.fields().stream().map(Field::name).toList());
    }

    @Test
    @DisplayName("文本便捷方法构造文本字段后收存")
    void textConvenienceCreatesTextField() {
        FormRequestOptions returned = options.text("title", "hello");
        assertSame(options, returned);
        Field field = options.fields().getFirst();
        assertInstanceOf(TextField.class, field);
        TextField textField = (TextField) field;
        assertEquals("title", textField.name());
        assertEquals("hello", textField.value());
    }

    @Test
    @DisplayName("二进制便捷方法构造二进制字段后收存")
    void binaryConvenienceCreatesBinaryField() {
        byte[] bytes = {1, 2};
        FormRequestOptions returned = options.binary("avatar", bytes, "image/png");
        assertSame(options, returned);
        Field field = options.fields().getFirst();
        assertInstanceOf(BinaryField.class, field);
        BinaryField binaryField = (BinaryField) field;
        assertEquals("avatar", binaryField.name());
        assertSame(bytes, binaryField.bytes());
        assertEquals("image/png", binaryField.fileType());
    }

    @Test
    @DisplayName("字段快照不可变且与内部脱钩")
    void fieldsSnapshotIsImmutableAndDetached() {
        options.text("a", "1");
        List<Field> snapshot = options.fields();
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.add(new TextField("b", "2")));
        options.text("b", "2");
        assertEquals(1, snapshot.size());
    }

    @Test
    @DisplayName("入参为 null 时拒绝，不产生部分写入")
    void nullArgumentsRejectedWithoutPartialWrite() {
        options.text("a", "1");
        assertThrows(NullPointerException.class, () -> options.addField(null));
        assertEquals(1, options.fields().size());
        assertThrows(NullPointerException.class, () -> options.text(null, "1"));
        assertThrows(NullPointerException.class, () -> options.text("b", null));
        assertThrows(NullPointerException.class, () -> options.binary(null, new byte[]{1}, "image/png"));
        assertThrows(NullPointerException.class, () -> options.binary("b", null, "image/png"));
        assertThrows(NullPointerException.class, () -> options.binary("b", new byte[]{1}, null));
        assertEquals(1, options.fields().size());
    }

    @Test
    @DisplayName("沿用基类的查询参数与请求头，链式返回本类类型")
    void inheritsBaseOptionsApi() {
        FormRequestOptions returned = options.queryParam("a", "1").addHeader("X-A", "1");
        assertSame(options, returned);
        assertEquals("1", options.queryParams().get("a"));
        assertEquals(List.of("1"), options.headers().values("X-A"));
    }
}
