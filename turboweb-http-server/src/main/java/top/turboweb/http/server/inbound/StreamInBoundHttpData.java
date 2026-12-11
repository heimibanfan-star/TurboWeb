package top.turboweb.http.server.inbound;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpRequest;
import reactor.core.publisher.Flux;

/**
 * 流式入站请求载体：请求头随载体一次性给出，请求体以热流分块交付，
 * 取代聚合后的整块请求体，使请求处理可以在请求体尚未收齐时开始。
 * <p>
 * {@link #receiveBody()} 返回单订阅热流：仅允许一个订阅者，订阅即开始消费已到达的分块，
 * 其后到达的分块随到随发。每个 {@link ByteBuf} 采用借用语义：仅在其 onNext 回调同步执行期间有效，
 * 回调返回后由流自动释放；订阅者如需跨回调或跨线程持有，须在该回调内自行 retain 并负责后续释放。
 * 订阅者取消或流异常终止时，尚未发射的分块由流统一释放。
 * </p>
 */
public interface StreamInBoundHttpData {

    /**
     * 获取请求头（请求行与消息头），不含请求体。
     * <p>请求头若为引用计数对象（整块请求作为头消息到达时），其引用随载体转移给最终消费方，
     * 由消费方用毕释放；非引用计数的请求头无释放义务。</p>
     *
     * @return 请求头
     */
    HttpRequest request();

    /**
     * 获取请求体分块热流。
     * <p>单订阅；已就绪的分块可能合并为一个组合分块交付；每个分块仅在 onNext 回调期间有效，回调返回后由流自动释放。
     * 订阅者如需保留分块（跨线程或异步处理），须在 onNext 内 retain 并自行释放。请求体收齐时流正常结束。</p>
     *
     * @return 请求体分块流
     */
    Flux<ByteBuf> receiveBody();

    /**
     * 异常终止请求体流：释放尚未交付的分块，订阅者以给定异常收场。
     * <p>幂等操作：重复调用不触发额外释放或信号。终止后入队的分块就地释放。
     * 调用方须确保终止信号仅触发一次（由载体内部守卫）。</p>
     *
     * @param cause 终止原因
     */
    void abort(Throwable cause);
}