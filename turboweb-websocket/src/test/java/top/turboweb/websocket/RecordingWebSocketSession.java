package top.turboweb.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 记录全部发送与关闭调用的会话替身。
 */
final class RecordingWebSocketSession implements WebSocketSession {

    /** 按调用顺序记录的方法名 */
    final List<String> calls = new ArrayList<>();

    /** 按调用顺序记录的发送载荷 */
    final List<Object> sent = new ArrayList<>();

    private final String path;

    private final HttpHeaders headers;

    RecordingWebSocketSession() {
        this("/ws/chat", new DefaultHttpHeaders());
    }

    RecordingWebSocketSession(String path, HttpHeaders headers) {
        this.path = path;
        this.headers = headers;
    }

    @Override
    public CompletableFuture<Void> sendText(String message) {
        calls.add("sendText");
        sent.add(message);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> sendBinary(byte[] message) {
        calls.add("sendBinary(byte[])");
        sent.add(message);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> sendBinary(ByteBuf byteBuf) {
        calls.add("sendBinary(ByteBuf)");
        sent.add(byteBuf);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> send(WebSocketFrame webSocketFrame) {
        calls.add("send");
        sent.add(webSocketFrame);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public HttpHeaders headers() {
        return headers;
    }

    @Override
    public CompletableFuture<Void> sendPing() {
        calls.add("sendPing");
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> close() {
        calls.add("close");
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public SocketAddress remoteAddress() {
        return new InetSocketAddress("127.0.0.1", 8080);
    }

    @Override
    public SocketAddress localAddress() {
        return new InetSocketAddress("127.0.0.1", 9090);
    }
}
