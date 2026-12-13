package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;

import java.util.concurrent.CompletableFuture;

/**
 * 空内容解析器：不承接任何内容类型，收取分块时不做任何收集与拷贝，产出内容恒为 {@code null}。
 *
 * <p>供 {@link HttpContentParserManager} 在无工厂命中时降级使用：请求体不解析，
 * 分块交付即丢弃，请求以无内容形态继续处理。
 *
 * <p>无请求态、无资源，单例跨请求共享。
 */
public final class VoidContentParser implements HttpContentParser {

    /** 全局唯一实例 */
    public static final VoidContentParser INSTANCE = new VoidContentParser();

    /** 消化凭据：空内容无内部工作，交付即消化完毕，跨请求共用一个已完成凭据 */
    private static final CompletableFuture<Void> CONSUMED = CompletableFuture.completedFuture(null);

    /** 内容凭据：空内容无收尾工作，跨请求共用一个已完成的空内容凭据 */
    private static final CompletableFuture<Object> CONTENT = CompletableFuture.completedFuture(null);

    /** 销毁凭据：空内容无资源可释放，跨请求共用一个已完成的销毁凭据 */
    private static final CompletableFuture<Void> DESTROYED = CompletableFuture.completedFuture(null);

    private VoidContentParser() {
    }

    /**
     * 丢弃分块：不读取、不拷贝、不 retain，分块由交付方在本调用返回后释放。
     *
     * @param chunk 请求体分块，忽略
     * @return 已完成的消化凭据，交付方可立即续订下一块
     */
    @Override
    public CompletableFuture<Void> offer(ByteBuf chunk) {
        // 空内容不收集任何字节，无待完成的工作
        return CONSUMED;
    }

    /**
     * 产出空内容凭据。
     *
     * @return 已完成的凭据，内容恒为 {@code null}
     */
    @Override
    public CompletableFuture<Object> parse() {
        return CONTENT;
    }

    /**
     * 销毁空内容解析器：无资源可释放，直接返回已完成凭据。
     *
     * @return 已完成的销毁凭据，跨请求共用
     */
    @Override
    public CompletableFuture<Void> destroy() {
        return DESTROYED;
    }
}