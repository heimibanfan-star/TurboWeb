package top.turboweb.client.declarative.encoder;

import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.client.declarative.parameter.MethodArgument;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.annotation.binder.BeanJson;
import top.turboweb.serializer.JsonSerializer;

import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * JSON 请求体内容编码器：仅承接标注了 {@link BeanJson} 注解的方法参数，
 * 将参数值序列化为单个 JSON 对象作为请求体；未标注 {@link BeanJson} 的参数不参与编码。
 *
 * <p>存在多个 {@link BeanJson} 参数时采用合并方式：各参数值先转为映射，
 * 按参数出现顺序逐条并入同一映射后整体序列化，同名键以后出现参数的取值为准。
 * 不存在 {@link BeanJson} 参数或取值为 {@code null} 时不并入任何条目，编码为空 JSON 对象。
 * 序列化结果以 debug 日志记录。</p>
 */
public class JsonContentEncoder implements ContentEncoder {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(JsonContentEncoder.class);

    private final JsonSerializer jsonSerializer;

    /**
     * 建立 JSON 内容编码器。
     *
     * @param jsonSerializer JSON 序列化器，承担参数值转映射与整体序列化，不能为 {@code null}
     * @throws NullPointerException 当 {@code jsonSerializer} 为 {@code null} 时抛出
     */
    public JsonContentEncoder(JsonSerializer jsonSerializer) {
        this.jsonSerializer = Objects.requireNonNull(jsonSerializer, "jsonSerializer must not be null");
    }

    /**
     * 编码请求体：筛选 {@link BeanJson} 参数并合并序列化为 JSON 字符串，
     * 按给定字符集编码为字节，编码结果以 debug 日志记录，
     * 编码字节与携带该字符集的内容类型定型于同一结果对象。
     *
     * @param methodArguments 方法参数数组，不能为 {@code null}
     * @param charset         编码字符集，不能为 {@code null}
     * @return 定型编码结果，不为 {@code null}
     * @throws NullPointerException 当 {@code methodArguments} 或 {@code charset} 为 {@code null} 时抛出
     */
    @Override
    public EncodedContent encode(MethodArgument[] methodArguments, Charset charset) {
        Objects.requireNonNull(methodArguments, "methodArguments must not be null");
        Objects.requireNonNull(charset, "charset must not be null");
        String json = mergeAndSerialize(methodArguments);
        byte[] body = json.getBytes(charset);
        log.debug("Encoded json request body: {}", json);
        return new EncodedContent(body, ContentType.create(ContentType.APPLICATION_JSON.getMimeType(), charset));
    }

    @Override
    public String supportedContentType() {
        return ContentType.APPLICATION_JSON.getMimeType();
    }

    /**
     * 筛选 {@link BeanJson} 参数，逐个转为映射后按参数出现顺序并入同一映射，
     * 整体序列化为 JSON 字符串；无命中参数时映射为空，序列化为空 JSON 对象。
     */
    private String mergeAndSerialize(MethodArgument[] methodArguments) {
        Map<String, Object> merged = Arrays.stream(methodArguments)
                .filter(argument -> argument.parameter().isAnnotationPresent(BeanJson.class)
                        && argument.argument() != null)
                .map(argument -> jsonSerializer.beanToMap(argument.argument()))
                .flatMap(beanMap -> beanMap.entrySet().stream())
                .collect(
                        LinkedHashMap::new,
                        (map, entry) -> map.put((String) entry.getKey(), entry.getValue()),
                        Map::putAll
                );
        return jsonSerializer.beanToJson(merged);
    }
}
