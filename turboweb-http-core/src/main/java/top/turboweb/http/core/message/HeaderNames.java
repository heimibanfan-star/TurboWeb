package top.turboweb.http.core.message;

/**
 * HTTP 头名常量：消息头读写两侧按名共用本类，避免散落的字符串字面量。
 * 头名大小写不敏感，常量按规范拼写记录。
 */
public final class HeaderNames {

    /** Origin 请求头：跨域请求的来源 */
    public static final String ORIGIN = "Origin";

    /** Access-Control-Request-Method 请求头：预检请求声明的实际请求方法 */
    public static final String ACCESS_CONTROL_REQUEST_METHOD = "Access-Control-Request-Method";

    /** Access-Control-Request-Headers 请求头：预检请求声明的自定义头清单 */
    public static final String ACCESS_CONTROL_REQUEST_HEADERS = "Access-Control-Request-Headers";

    /** Set-Cookie 响应头：向客户端下发 Cookie */
    public static final String SET_COOKIE = "Set-Cookie";

    /** Content-Type 头：声明消息体的内容类型 */
    public static final String CONTENT_TYPE = "Content-Type";

    private HeaderNames() {
    }
}