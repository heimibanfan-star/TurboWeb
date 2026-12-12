package top.turboweb.http.orchestrator.parser;

import io.netty.buffer.ByteBuf;
import reactor.core.publisher.Flux;

import java.io.ByteArrayOutputStream;
import java.util.Objects;

/**
 * 请求体分块流的阻塞消费工具：把热流的分块逐批取到调用线程上消费，
 * 供内容解析器在一次解析调用内消费完请求体。
 * <p>
 * 分块采用借用语义，仅在交付回调内有效。本工具在回调内把分块字节拷贝为堆上数组后再移交，
 * 消费动作因而在调用线程执行：既不在分块失效后读取它，也不把解析开销压在通道的 IO 线程上。
 * </p>
 * <p>
 * 需求量按一次一批给出：取用一批后才续订下一批，形成停等背压，使入站门的队列水位得以生效。
 * 一批可能由多个就绪分块合并而成，请求体字节总量上限不由本工具承担。
 * </p>
 */
public final class HttpBodyConsumer {

    private HttpBodyConsumer() {
    }

    /**
     * 逐批取用请求体分块的字节副本：迭代在调用线程阻塞等待下一批，
     * 请求体收齐时迭代正常结束，流异常终止时以该异常抛出。
     * <p>迭代即订阅，单订阅的请求体流只可迭代一次。</p>
     *
     * @param body 请求体分块流，不能为 null
     * @return 分块字节副本的可迭代视图，每个元素为一批的完整字节
     */
    public static Iterable<byte[]> chunks(Flux<ByteBuf> body) {
        Objects.requireNonNull(body, "body can not be null");
        return body.map(HttpBodyConsumer::copyOf).toIterable(1);
    }

    /**
     * 取尽请求体并拼接为完整字节数组。
     *
     * @param body 请求体分块流，不能为 null
     * @return 请求体全部字节，无请求体时为空数组
     */
    public static byte[] readAll(Flux<ByteBuf> body) {
        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        for (byte[] chunk : chunks(body)) {
            collected.writeBytes(chunk);
        }
        return collected.toByteArray();
    }

    /** 在交付回调内拷贝分块字节：回调返回后分块即被流释放，副本不受影响。 */
    private static byte[] copyOf(ByteBuf buf) {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), bytes);
        return bytes;
    }
}
