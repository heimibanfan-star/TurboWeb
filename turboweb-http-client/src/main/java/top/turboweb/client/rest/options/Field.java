package top.turboweb.client.rest.options;

/**
 * 表单字段的契约：以字段名标识一个提交项，具体取值由实现类承载。
 * 同名字段可出现多条，由收存方按添加顺序保留。
 */
public interface Field {

    /**
     * 获取字段名。
     *
     * @return 字段名，永不为 {@code null}
     */
    String name();
}
