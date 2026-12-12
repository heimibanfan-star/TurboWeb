package top.turboweb.http.testkit;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import reactor.core.publisher.Flux;
import top.turboweb.http.server.inbound.GateInboundHttpData;

/**
 * 流式请求载体夹具：把整块请求或请求头适配为编排器与内容解析器收取的载体，
 * 供不启通道、不写 socket 的用例复用。
 *
 * <p>载体取入站门的真实实现，读信号与终止信号留空操作：用例只观察请求体交付与引用归还，
 * 读控裁决由入站门自己的用例钉住。
 *
 * <p>{@link #of} 入队的分块自行 retain，交付后由流归还，整块请求自身的引用不受影响，
 * 仍由调用方在 {@code finally} 里释放；请求体未被消费时由编排器终止载体归还。
 */
public final class Carriers {

    private Carriers() {
    }

    /**
     * 把整块请求适配为请求体已收齐的载体：请求头即整块请求，
     * 请求体作为单个分块入队后收齐，订阅即交付。
     *
     * @param request 整块请求
     * @return 请求体已收齐的载体
     */
    public static GateInboundHttpData of(FullHttpRequest request) {
        GateInboundHttpData carrier = streaming(request);
        ByteBuf content = request.content();
        if (content.isReadable()) {
            carrier.enqueue(content.retain());
        }
        carrier.complete();
        return carrier;
    }

    /**
     * 取整块请求的请求体分块流：载体请求体已收齐，订阅即交付单个分块。
     *
     * @param request 整块请求
     * @return 请求体分块流
     */
    public static Flux<ByteBuf> bodyOf(FullHttpRequest request) {
        return of(request).receiveBody();
    }

    /**
     * 按给定分块建立请求体已收齐的载体：请求头原样取用（其自带的请求体不参与交付），
     * 每个字节数组拷贝为一个分块入队，入队完毕即收齐。
     * <p>用于钉住跨分块边界的解析行为：分块切分点由调用方给定。</p>
     *
     * @param head   请求头
     * @param chunks 请求体分块字节，按给定顺序入队
     * @return 请求体已收齐的载体
     */
    public static GateInboundHttpData ofChunks(HttpRequest head, byte[]... chunks) {
        GateInboundHttpData carrier = streaming(head);
        for (byte[] chunk : chunks) {
            carrier.enqueue(Unpooled.copiedBuffer(chunk));
        }
        carrier.complete();
        return carrier;
    }

    /**
     * 取按给定分块切分的请求体分块流。
     *
     * @param head   请求头
     * @param chunks 请求体分块字节，按给定顺序交付
     * @return 请求体分块流
     */
    public static Flux<ByteBuf> bodyOfChunks(HttpRequest head, byte[]... chunks) {
        return ofChunks(head, chunks).receiveBody();
    }

    /**
     * 建立请求体尚未收齐的载体：请求头就位，分块由调用方逐个入队，
     * 收齐与终止的时机由调用方掌握。
     *
     * @param head 请求头
     * @return 请求体未收齐的载体
     */
    public static GateInboundHttpData streaming(HttpRequest head) {
        return new GateInboundHttpData(head, () -> {
        }, () -> {
        });
    }
}
