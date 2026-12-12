package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;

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

    private VoidContentParser() {
    }

    /**
     * 丢弃分块：不读取、不拷贝、不 retain，分块由交付方在本调用返回后释放。
     *
     * @param chunk 请求体分块，忽略
     */
    @Override
    public void offer(ByteBuf chunk) {
        // 空内容不收集任何字节
    }

    /**
     * 产出空内容。
     *
     * @return 恒为 {@code null}
     */
    @Override
    public Object parse() {
        return null;
    }
}