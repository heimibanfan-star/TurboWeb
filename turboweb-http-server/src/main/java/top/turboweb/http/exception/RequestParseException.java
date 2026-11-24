package top.turboweb.http.exception;

import top.turboweb.http.core.message.StatusLine;

/**
 * HTTP请求解析失败异常：请求行参数、请求体或 Content-Type 不能按预期格式解析或转换时抛出。
 * 异常携带响应状态行，没有处理器命中时由兜底按该状态行生成错误页。
 */
public class RequestParseException extends HttpStatusException {

    public RequestParseException(String msg, StatusLine status) {
        super(msg, status);
    }

    public RequestParseException(Throwable cause, StatusLine status) {
        super(cause, status);
    }
}