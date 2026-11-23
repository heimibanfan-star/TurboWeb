package top.turboweb.client.rest.options;

import java.util.Objects;

/**
 * 二进制字段：以一段字节内容提交的表单项，名称、内容与文件类型经构造器定型。
 *
 * <p>内容按引用承载，不在此拷贝；文件类型为 MIME 类型原文。
 * 三个属性均不能为 {@code null}。</p>
 */
public class BinaryField implements Field {

    /**
     * 字段名
     */
    private final String name;

    /**
     * 字段内容字节
     */
    private final byte[] bytes;

    /**
     * 文件类型：MIME 类型原文
     */
    private final String fileType;

    /**
     * 建立指定名称、内容与文件类型的二进制字段。
     *
     * @param name     字段名，不能为 {@code null}
     * @param bytes    字段内容，不能为 {@code null}
     * @param fileType 文件类型，MIME 类型原文，不能为 {@code null}
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    public BinaryField(String name, byte[] bytes, String fileType) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.bytes = Objects.requireNonNull(bytes, "bytes must not be null");
        this.fileType = Objects.requireNonNull(fileType, "fileType must not be null");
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
     * 获取字段内容，返回构造器所传入的同一数组。
     *
     * @return 字段内容字节
     */
    public byte[] bytes() {
        return bytes;
    }

    /**
     * 获取文件类型。
     *
     * @return MIME 类型原文
     */
    public String fileType() {
        return fileType;
    }
}
