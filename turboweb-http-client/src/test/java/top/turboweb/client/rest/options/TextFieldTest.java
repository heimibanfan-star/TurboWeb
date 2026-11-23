package top.turboweb.client.rest.options;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 文本字段用例：名称与取值经构造器定型，读取返回构造器所传入的同一实例，
 * 入参校验在写入之前。
 */
class TextFieldTest {

    @Test
    @DisplayName("构造器承载名称与取值")
    void constructorCarriesNameAndValue() {
        TextField field = new TextField("title", "hello");
        assertEquals("title", field.name());
        assertEquals("hello", field.value());
    }

    @Test
    @DisplayName("名称为 null 时拒绝")
    void nullNameRejected() {
        assertThrows(NullPointerException.class, () -> new TextField(null, "hello"));
    }

    @Test
    @DisplayName("取值为 null 时拒绝")
    void nullValueRejected() {
        assertThrows(NullPointerException.class, () -> new TextField("title", null));
    }
}
