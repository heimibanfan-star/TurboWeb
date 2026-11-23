package top.turboweb.client.rest.options;

import java.util.Objects;

/**
 * 文本字段：以单条文本取值提交的表单项，名称与取值经构造器定型。
 *
 * <p>取值按引用承载，不在此拷贝；字段名与取值均不能为 {@code null}。</p>
 */
public class TextField implements Field {

    /**
     * 字段名
     */
    private final String name;

    /**
     * 字段取值原文
     */
    private final String value;

    /**
     * 建立指定名称与取值的文本字段。
     *
     * @param name  字段名，不能为 {@code null}
     * @param value 字段取值，不能为 {@code null}
     * @throws NullPointerException 当 {@code name} 或 {@code value} 为 {@code null} 时抛出
     */
    public TextField(String name, String value) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.value = Objects.requireNonNull(value, "value must not be null");
    }

    /**
     * 获取字段名。
     *
     * @return 字段名
     */
    @Override
    public String name() {
        return name;
    }

    /**
     * 获取字段取值，返回构造器所传入的同一实例。
     *
     * @return 字段取值
     */
    public String value() {
        return value;
    }
}
