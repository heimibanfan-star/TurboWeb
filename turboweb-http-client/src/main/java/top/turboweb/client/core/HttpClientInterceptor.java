package top.turboweb.client.core;

import top.turboweb.http.core.message.HttpRequestMessage;

/**
 * http 客户端拦截器：在请求消息上线前读取或改写这条消息。
 *
 * <p>聚合请求与流式请求都先经请求拦截再上线；响应侧不设拦截点，
 * 流式响应的响应头、分块与终态归调用方提供的 {@link StreamHandler} 处置。</p>
 *
 * <p>装配方按注册顺序串联多个拦截器，后注册的看到先注册改写后的消息。</p>
 */
public interface HttpClientInterceptor {

    /**
     * 拦截一条待发出的请求消息：消息头可读写；
     * 请求行与请求体内容由消息构造期固定，不应改动。
     *
     * @param request 待发出的请求消息，不能为空
     */
    default void interceptRequest(HttpRequestMessage<byte[]> request) {
    }
}
