package top.turboweb.client.declarative.result;

import top.turboweb.http.core.message.ByteResponseMessage;

import java.lang.reflect.Method;

/**
 * 返回值处理器：结合被调方法与响应消息，转换为声明式方法的返回值。
 */
public interface ReturnValueHandler {

    /**
     * 将响应消息转换为方法返回值。
     *
     * @param message 响应消息，不能为 {@code null}
     * @param method  声明式接口的被调方法，不能为 {@code null}，
     *                实现方以其声明返回类型与标注为转换依据
     * @return 转换后的返回值
     * @throws NullPointerException 当 {@code message} 或 {@code method} 为 {@code null} 时抛出
     */
    Object handle(ByteResponseMessage message, Method method);
}
