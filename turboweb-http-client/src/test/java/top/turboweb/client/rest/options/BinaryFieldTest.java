package top.turboweb.client.rest.options;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 二进制字段用例：名称、内容与文件类型经构造器定型，内容按引用承载，
 * 入参校验在写入之前。
 */
class BinaryFieldTest {

    @Test
    @DisplayName("构造器承载名称、内容与文件类型")
    void constructorCarriesNameContentAndFileType() {
        byte[] bytes = {1, 2, 3};
        BinaryField field = new BinaryField("avatar", bytes, "image/png");
        assertEquals("avatar", field.name());
        assertSame(bytes, field.bytes());
        assertEquals("image/png", field.fileType());
    }

    @Test
    @DisplayName("名称为 null 时拒绝")
    void nullNameRejected() {
        assertThrows(NullPointerException.class,
                () -> new BinaryField(null, new byte[]{1}, "image/png"));
    }

    @Test
    @DisplayName("内容为 null 时拒绝")
    void nullBytesRejected() {
        assertThrows(NullPointerException.class,
                () -> new BinaryField("avatar", null, "image/png"));
    }

    @Test
    @DisplayName("文件类型为 null 时拒绝")
    void nullFileTypeRejected() {
        assertThrows(NullPointerException.class,
                () -> new BinaryField("avatar", new byte[]{1}, null));
    }
}
