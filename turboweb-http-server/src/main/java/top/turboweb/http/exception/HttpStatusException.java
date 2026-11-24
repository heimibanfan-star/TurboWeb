package top.turboweb.http.exception;

import top.turboweb.http.core.message.StatusLine;

import java.util.Objects;

/**
 * 携带响应状态行的异常基类：没有异常处理器命中时按状态行生成兜底响应，
 * 客户端状态码(4xx)生成消息错误页，服务器状态码(5xx)走 500 异常栈兜底页并记录错误日志。
 */
public abstract class HttpStatusException extends RuntimeException {

    private final StatusLine status;

    /**
     * 以消息与响应状态行构造异常
     *
     * @param message 异常消息
     * @param status  响应状态行，不能为空
     * @throws NullPointerException 当 {@code status} 为 {@code null} 时抛出
     */
    protected HttpStatusException(String message, StatusLine status) {
        super(message);
        this.status = Objects.requireNonNull(status, "status must not be null");
    }

    /**
     * 以原因与响应状态行构造异常
     *
     * @param cause  异常原因
     * @param status 响应状态行，不能为空
     * @throws NullPointerException 当 {@code status} 为 {@code null} 时抛出
     */
    protected HttpStatusException(Throwable cause, StatusLine status) {
        super(cause);
        this.status = Objects.requireNonNull(status, "status must not be null");
    }

    /**
     * 异常携带的响应状态行
     *
     * @return 响应状态行
     */
    public StatusLine getStatus() {
        return status;
    }
}