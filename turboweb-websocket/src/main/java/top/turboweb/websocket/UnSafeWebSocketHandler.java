package top.turboweb.websocket;

import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

/**
 * websocket裸帧处理器，按帧类型分别提供回调。
 * <p>
 * 回调入参是管道收到的 Netty 原始帧对象，而非解析后的消息内容：文本帧的文本、二进制帧的
 * 字节内容均由实现方自帧上自行读取。帧的引用计数由调用方管理，回调返回后不再持有该帧，
 * 实现方不得留存帧对象，也不得在回调中释放该帧。
 * </p>
 * <p>
 * 线程与顺序语义：{@link #onOpen} 与 {@link #onClose} 在连接所属的事件循环线程上同步执行，
 * 同一连接的两者固定为同一线程，实现方不得在其中阻塞，否则会滞连同一条事件循环上的其它连接。
 * 四个帧回调经微任务执行器执行，默认实现不占用事件循环线程：同一会话的帧按到达顺序逐个回调，
 * 同一时刻至多一个帧在途，不同会话之间互不阻塞。{@link #onOpen} 与 {@link #onClose} 成对回调，
 * 握手完成前即断开的连接两者都不回调。{@link #onOpen} 先于该会话的任何帧回调完成；
 * {@link #onClose} 则可能与一个在途的帧回调并发，且不等待在途帧结束；关闭时仍留在待执行队列中的帧
 * 直接丢弃、不再回调，已从队列取出的在途帧照常执行完毕。
 * </p>
 */
public interface UnSafeWebSocketHandler {

    /**
     * 链接建立时调度
     *
     * @param session websocket session会话
     */
    void onOpen(WebSocketSession session);

    /**
     * 处理收到文本帧
     *
     * @param session websocket session会话
     * @param textWebSocketFrame Netty原始文本帧
     */
    void onUnSafeText(WebSocketSession session, TextWebSocketFrame textWebSocketFrame);

    /**
     * 处理收到二进制帧
     *
     * @param session websocket session会话
     * @param binaryWebSocketFrame Netty原始二进制帧
     */
    void onUnSafeBinary(WebSocketSession session, BinaryWebSocketFrame binaryWebSocketFrame);

    /**
     * 处理收到ping帧
     *
     * @param session websocket session会话
     * @param pingWebSocketFrame Netty原始ping帧
     */
    void onUnSafePing(WebSocketSession session, PingWebSocketFrame pingWebSocketFrame);

    /**
     * 处理收到pong帧
     *
     * @param session websocket session会话
     * @param pongWebSocketFrame Netty原始pong帧
     */
    void onUnSafePong(WebSocketSession session, PongWebSocketFrame pongWebSocketFrame);

    /**
     * 处理连接关闭：会话建立后连接失效时回调一次，在事件循环线程上执行。
     *
     * @param session websocket session会话，回调时不为null
     */
    void onClose(WebSocketSession session);
}