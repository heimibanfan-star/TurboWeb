package top.turboweb.client.declarative.encoder;

import top.turboweb.client.declarative.parameter.MethodArgument;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 请求体内容编码器：将方法参数编码为请求体内容，产出定型编码结果。
 *
 * <p>实现类声明自己承接的参数语义并执行编码，编码字节与内容类型在
 * 同一 {@link EncodedContent} 中定型；内容类型携带实际使用的编码字符集，
 * 与编码字节同源，每次编码调用产出新实例。</p>
 */
public interface ContentEncoder {

    /**
     * 按给定字符集编码方法参数为请求体内容。
     *
     * @param methodArguments 方法参数数组，不能为 {@code null}
     * @param charset         编码字符集，不能为 {@code null}
     * @return 定型编码结果，不为 {@code null}
     * @throws NullPointerException 当 {@code methodArguments} 或 {@code charset} 为 {@code null} 时抛出
     */
    EncodedContent encode(MethodArgument[] methodArguments, Charset charset);

    /**
     * 编码方法参数为请求体内容，字符集缺省为 UTF-8。
     *
     * @param methodArguments 方法参数数组，不能为 {@code null}
     * @return 定型编码结果，不为 {@code null}
     * @throws NullPointerException 当 {@code methodArguments} 为 {@code null} 时抛出
     */
    default EncodedContent encode(MethodArgument[] methodArguments) {
        return encode(methodArguments, StandardCharsets.UTF_8);
    }

    /**
     * 支持的内容类型
     *
     * @return 内容类型
     */
    String supportedContentType();
}
