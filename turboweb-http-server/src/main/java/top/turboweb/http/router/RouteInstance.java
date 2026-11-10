package top.turboweb.http.router;

import java.util.Objects;

/**
 * 路由实例值对象:一条记录承载一个路由处理器的路由类、处理器实例与可选路由前缀。
 *
 * <p>路由类决定注解扫描的范围,处理器实例承接方法调用,两者必须配套:路由类不是实例的类
 * 自身、父类或实现的接口时,扫出的方法无法绑定到实例上调用,构造期即拒绝。
 * 类型缺省时取实例的运行时类。前缀可选,null 与空串视为无前缀;
 * 路径形状的规整(斜杠补齐裁除、连续斜杠拒绝)归路径合并方处理,本类不预处理。
 */
public record RouteInstance(String prefix, Class<?> targetClass, Object instance) {

    /**
     * 构建路由实例:归一前缀与路由类,并校验两者与实例配套
     *
     * @param prefix 路由前缀,null 视为无前缀
     * @param targetClass 路由类,注解扫描以此类为准;null 取实例的运行时类
     * @param instance 路由处理器实例,不能为 null
     * @throws NullPointerException instance 为 null
     * @throws IllegalArgumentException 路由类与实例不配套,即实例不是路由类的实例
     */
    public RouteInstance {
        Objects.requireNonNull(instance, "instance must not be null");
        prefix = prefix == null ? "" : prefix;
        targetClass = targetClass != null ? targetClass : instance.getClass();
        if (!targetClass.isInstance(instance)) {
            throw new IllegalArgumentException(
                    "targetClass must be the instance's class, a supertype of it or an interface it implements: "
                            + targetClass.getName() + " is not an instance type of " + instance.getClass().getName());
        }
    }

    /**
     * 以实例构建路由实例:路由类取实例的运行时类,无前缀
     *
     * @param instance 路由处理器实例,不能为 null
     * @throws NullPointerException instance 为 null
     */
    public RouteInstance(Object instance) {
        this(null, null, instance);
    }

    /**
     * 以前缀与实例构建路由实例:路由类取实例的运行时类
     *
     * @param prefix 路由前缀,null 视为无前缀
     * @param instance 路由处理器实例,不能为 null
     * @throws NullPointerException instance 为 null
     */
    public RouteInstance(String prefix, Object instance) {
        this(prefix, null, instance);
    }

    /**
     * 以路由类与实例构建路由实例:无前缀
     *
     * @param targetClass 路由类,注解扫描以此类为准;null 取实例的运行时类
     * @param instance 路由处理器实例,不能为 null
     * @throws NullPointerException instance 为 null
     * @throws IllegalArgumentException 路由类与实例不配套,即实例不是路由类的实例
     */
    public RouteInstance(Class<?> targetClass, Object instance) {
        this(null, targetClass, instance);
    }
}
