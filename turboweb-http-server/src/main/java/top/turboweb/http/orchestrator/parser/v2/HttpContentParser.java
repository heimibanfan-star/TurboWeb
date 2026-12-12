package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;

/**
 * http内容解析器：逐块收取请求体，收齐后产出内容对象，具体内容类型由实现定义。
 *
 * <p>解析器按请求创建、单请求独占，由 {@link HttpContentParserFactory#newParser} 产出，
 * 实现可在实例内持有本次请求的收集状态，不要求线程安全。
 *
 * <p><b>调用时序：</b>调用方按分块到达顺序逐次调用 {@link #offer(ByteBuf)}，
 * 全部交付完毕后调用一次 {@link #parse()} 取内容对象；{@code parse} 之后不再交付分块。
 */
public interface HttpContentParser {

    /**
     * 收取一个请求体分块。
     * <p>分块采用借用语义，仅在本调用内有效，调用返回后由交付方释放：
     * 实现不得 retain 分块，需留存内容须在调用内拷贝出所需字节。</p>
     * <p>本方法在请求体的交付线程上同步调用，实现不得阻塞该线程；
     * 耗时处理由实现自行卸载到内部工作线程。</p>
     *
     * @param chunk 请求体分块，不为 {@code null}；可读字节即本次交付的内容，可能为空块
     */
    void offer(ByteBuf chunk);

    /**
     * 产出解析后的内容对象。
     * <p>在全部分块交付完毕后调用一次，实现负责等待内部尚未完成的工作就位后再返回。</p>
     *
     * @return 解析出的内容对象；无内容可产出时返回 {@code null}
     */
    Object parse();
}