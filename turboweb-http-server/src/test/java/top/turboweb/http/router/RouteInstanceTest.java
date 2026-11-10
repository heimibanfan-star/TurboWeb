package top.turboweb.http.router;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RouteInstance 值对象单元测试:四种构造器的分量归一(缺省路由类回落实例运行时的类、
 * null 前缀归一为空串)、路由类与实例配套校验(自身类、父类、实现的接口放行,
 * 无关类拒绝)、实例判空。
 */
class RouteInstanceTest {

    static class Foo {
    }

    static class Sub extends Foo {
    }

    interface Bar {
    }

    static class BarImpl implements Bar {
    }

    @Test
    void instanceOnlyDerivesRuntimeClassAndNoPrefix() {
        Sub instance = new Sub();
        RouteInstance routeInstance = new RouteInstance(instance);
        assertEquals("", routeInstance.prefix(), "缺省无前缀,归一为空串");
        assertSame(Sub.class, routeInstance.targetClass(), "缺省路由类取实例运行时的类");
        assertSame(instance, routeInstance.instance());
    }

    @Test
    void prefixWithInstanceDerivesRuntimeClass() {
        RouteInstance routeInstance = new RouteInstance("/v1", new Sub());
        assertEquals("/v1", routeInstance.prefix());
        assertSame(Sub.class, routeInstance.targetClass(), "前缀构造器同样回落到实例运行时的类");
    }

    @Test
    void classWithInstanceKeepsGivenClass() {
        RouteInstance routeInstance = new RouteInstance(Foo.class, new Sub());
        assertEquals("", routeInstance.prefix(), "类型构造器不带前缀");
        assertSame(Foo.class, routeInstance.targetClass(), "显式给出的路由类原样保留");
    }

    @Test
    void fullArgsConstructorCarriesAllComponents() {
        Sub instance = new Sub();
        RouteInstance routeInstance = new RouteInstance("/v1", Foo.class, instance);
        assertEquals("/v1", routeInstance.prefix());
        assertSame(Foo.class, routeInstance.targetClass());
        assertSame(instance, routeInstance.instance());
    }

    @Test
    void nullPrefixNormalizesToEmpty() {
        RouteInstance routeInstance = new RouteInstance((String) null, new Sub());
        assertEquals("", routeInstance.prefix(), "null 前缀归一为空串,取值不吐 null");
    }

    @Test
    void nullClassFallsBackToRuntimeClass() {
        RouteInstance routeInstance = new RouteInstance((Class<?>) null, new Sub());
        assertSame(Sub.class, routeInstance.targetClass(), "路由类为 null 取实例的运行时类");
    }

    @Test
    void superclassIsAccepted() {
        RouteInstance routeInstance = new RouteInstance(Foo.class, new Sub());
        assertSame(Foo.class, routeInstance.targetClass(), "父类扫描子类实例调用属配套用法");
    }

    @Test
    void interfaceImplementedByInstanceIsAccepted() {
        RouteInstance routeInstance = new RouteInstance(Bar.class, new BarImpl());
        assertSame(Bar.class, routeInstance.targetClass(), "接口扫描实现类实例调用属配套用法");
    }

    @Test
    void unrelatedClassIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new RouteInstance(Foo.class, new BarImpl()),
                "路由类与实例不配套时,扫出的方法无法绑定到实例调用,构造期即拒");
        assertTrue(error.getMessage().contains("not an instance type of"), "拒绝文案点明配套关系");
    }

    @Test
    void nullInstanceIsRejected() {
        NullPointerException error = assertThrows(NullPointerException.class,
                () -> new RouteInstance((Object) null));
        assertEquals("instance must not be null", error.getMessage());
    }
}
