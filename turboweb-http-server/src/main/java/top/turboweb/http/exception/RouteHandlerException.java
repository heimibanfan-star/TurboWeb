package top.turboweb.http.exception;

import top.turboweb.http.core.message.StatusLine;

import java.util.Objects;

/**
 * 路由相关的异常
 */
public class RouteHandlerException extends HttpStatusException {

    /**
     * 路由异常错误码:每个码携带数值编号与兜底响应使用的状态行。
     * 客户端状态码(4xx)在异常兜底时按对应状态码生成消息错误页,
     * 服务器状态码(5xx)走 500 异常栈兜底页并记录错误日志。
     */
    public enum ErrorCode {
        /** 路由未匹配:路径无对应处理器,或请求方式与已登记的均不一致 */
        RouterNotMatch(10001, StatusLine.NOT_FOUND),
        /** 调用出错:目标方法抛出的非运行时异常,包装后由本码承载 */
        RouterInvokeError(10003, StatusLine.INTERNAL_SERVER_ERROR),
        /** 定义展开错误:路由处理器构造期目标方法不可访问,或参数定义使用不支持的集合类型 */
        RouterDefinitionCreateError(10004, StatusLine.INTERNAL_SERVER_ERROR),
        /** 缺少必要参数:必填查询参数缺值 */
        MissingParamError(10005, StatusLine.BAD_REQUEST),
        /** 参数解码错误:路径或查询参数的百分号转义畸形,URI 侧解码在路由装配点拦截后按 400 报告 */
        ParamDecodeError(10006, StatusLine.BAD_REQUEST);

        private final int value;
        private final StatusLine statusLine;

        ErrorCode(int value, StatusLine statusLine) {
            this.value = value;
            this.statusLine = statusLine;
        }

        public int getValue() {
            return value;
        }

        public StatusLine getHttpStatus() {
            return statusLine;
        }
    }

    private final ErrorCode code;

    public RouteHandlerException(String message, ErrorCode code) {
        super(message, Objects.requireNonNull(code, "code must not be null").getHttpStatus());
        this.code = code;
    }

    public RouteHandlerException(Throwable e, ErrorCode code) {
        super(e, Objects.requireNonNull(code, "code must not be null").getHttpStatus());
        this.code = code;
    }

    public ErrorCode getCode() {
        return code;
    }
}