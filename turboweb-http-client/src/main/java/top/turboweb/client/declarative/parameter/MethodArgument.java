package top.turboweb.client.declarative.parameter;

import java.lang.reflect.Parameter;

/**
 * 方法参数，用于描述当前参数的反射信息
 *
 * @param parameter 参数元信息
 * @param argument  参数值
 */
public record MethodArgument(Parameter parameter, Object argument) {
}
