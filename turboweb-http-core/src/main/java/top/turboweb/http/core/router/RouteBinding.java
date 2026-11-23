package top.turboweb.http.core.router;

import top.turboweb.http.core.message.HttpRequestMethod;

/**
 * 请求方式标注的解析结果:标注对应的请求方式与标注给出的路径。
 *
 * @param method 请求方式
 * @param path 标注路径原文,不保证标准形态
 */
public record RouteBinding(HttpRequestMethod method, String path) {
}
