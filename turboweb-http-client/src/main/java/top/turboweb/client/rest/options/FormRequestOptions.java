package top.turboweb.client.rest.options;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 携带表单字段的请求选项：在基类的查询参数与请求头之上，按顺序收存待提交的表单字段。
 *
 * <p>字段以 {@link Field} 收存，同名字段可出现多条并按添加顺序保留；
 * 除直接收存字段外，另提供文本与二进制两条便捷方法，按入参构造对应实现类后收存。
 * 读取字段返回快照：不可变列表，后续写入不在快照中可见。链式方法（含继承自基类的
 * 查询参数与请求头方法）均返回本类类型。</p>
 */
public class FormRequestOptions extends AbstractRequestOptions<FormRequestOptions> {

    /**
     * 表单字段：按添加顺序排列，同名字段各自保留
     */
    private final List<Field> fields = new ArrayList<>();

    /**
     * 收存一条表单字段。
     *
     * @param field 表单字段，不能为 {@code null}
     * @return 本实例，类型为本类
     * @throws NullPointerException 当 {@code field} 为 {@code null} 时抛出
     */
    public FormRequestOptions addField(Field field) {
        fields.add(Objects.requireNonNull(field, "field must not be null"));
        return self();
    }

    /**
     * 以名称与取值构造文本字段后收存。
     *
     * @param name  字段名，不能为 {@code null}
     * @param value 字段取值，不能为 {@code null}
     * @return 本实例，类型为本类
     * @throws NullPointerException 当 {@code name} 或 {@code value} 为 {@code null} 时抛出
     */
    public FormRequestOptions text(String name, String value) {
        return addField(new TextField(name, value));
    }

    /**
     * 以名称、内容与文件类型构造二进制字段后收存。
     *
     * @param name     字段名，不能为 {@code null}
     * @param bytes    字段内容，不能为 {@code null}
     * @param fileType 文件类型，MIME 类型原文，不能为 {@code null}
     * @return 本实例，类型为本类
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    public FormRequestOptions binary(String name, byte[] bytes, String fileType) {
        return addField(new BinaryField(name, bytes, fileType));
    }

    /**
     * 获取表单字段快照：按添加顺序排列，同名字段各自保留。
     * 返回的列表为不可变视图，后续写入不在快照中可见。
     *
     * @return 表单字段快照
     */
    public List<Field> fields() {
        return Collections.unmodifiableList(new ArrayList<>(fields));
    }
}
