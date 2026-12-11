package top.turboweb.http.session;

/**
 * 会话相关 Cookie 名常量：会话标识的读取与下发两侧按名共用本类，避免散落的字符串字面量。
 */
public final class SessionCookieNames {

    /** 会话标识 Cookie 名：会话 ID 经此名在客户端往返 */
    public static final String JSESSIONID = "JSESSIONID";

    private SessionCookieNames() {
    }
}