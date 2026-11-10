package top.turboweb.client.declarative;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.matcher.ElementMatchers;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 远程 http 代理处理器：用 ByteBuddy 为传入的接口类型生成代理实例，
 * 接口全部方法委托给传入的 {@link RemoteHttpProxy} 配置实例承接。
 * 代理类型按接口与配置组合定型，同一组合只生成一次，后续复用。
 */
public class RemoteHttpProxyProcessor {

    private final ConcurrentHashMap<GenerationKey, Class<?>> proxyTypes = new ConcurrentHashMap<>();

    /**
     * 为给定接口生成代理实例，方法调用经给定代理配置承接。
     *
     * @param type  待代理接口，不能为 {@code null}
     * @param proxy 代理配置，不能为 {@code null}
     * @param <T>   待代理接口类型
     * @return 代理实例，可转型为该接口
     * @throws NullPointerException     当 {@code type} 或 {@code proxy} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code type} 不是接口时抛出
     * @throws IllegalStateException    当代理类实例化失败时抛出
     */
    public <T> T process(Class<T> type, RemoteHttpProxy proxy) {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(proxy, "proxy must not be null");
        if (!type.isInterface()) {
            throw new IllegalArgumentException("Proxy target must be an interface: " + type.getName());
        }
        try {
            Class<?> proxyType = proxyTypes.computeIfAbsent(new GenerationKey(type, proxy),
                    key -> generateProxyType(key.type(), key.proxy()));
            return type.cast(proxyType.getDeclaredConstructor().newInstance());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to instantiate proxy for " + type.getName(), e);
        }
    }

    /**
     * 生成代理类型：以 Object 为父类实现传入接口，接口全部方法委托给代理配置实例。
     */
    private Class<?> generateProxyType(Class<?> type, RemoteHttpProxy proxy) {
        try (DynamicType.Unloaded<?> unloaded = new ByteBuddy()
                .subclass(Object.class)
                .implement(type)
                .method(ElementMatchers.any())
                .intercept(MethodDelegation.to(proxy))
                .make()) {
            return unloaded.load(type.getClassLoader()).getLoaded();
        }
    }

    /**
     * 代理类型的生成键：接口与代理配置共同定型一个代理类型，
     * 配置按实例同一性参与判等，同一配置实例复用同一代理类型。
     */
    private record GenerationKey(Class<?> type, RemoteHttpProxy proxy) {
    }
}
