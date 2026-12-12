package top.turboweb.http.orchestrator.parser;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.multipart.Attribute;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.handler.codec.http.multipart.FileUpload;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder;
import io.netty.handler.codec.http.multipart.InterfaceHttpData;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import reactor.core.publisher.Flux;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.MultipartFile;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.request.FormRequestMessage;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 表单内容解析器：同时承接 {@code application/x-www-form-urlencoded} 与
 * {@code multipart/form-data} 请求体，解析产出 {@link FormRequestMessage.FormData}；
 * 多部分请求体产出其子类 {@link FormRequestMessage.MultipartFormData}，
 * 解码器随内容对象移交、由其承担释放锚职责。
 */
public class FormContentParser implements HttpContentParser {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(FormContentParser.class);

    /** 表单字段数上限，沿用解码器的缺省取值，超出即拒绝。 */
    private static final int MAX_FORM_FIELDS = 128;

    /**
     * 单字段缓冲字节上限取关闭值：请求体逐块喂入时同一字段可能跨多个分块累积，
     * 解码器缺省的上限会把尚未收齐的长字段判为超长而拒绝。
     */
    private static final int FIELD_BUFFER_LIMIT_DISABLED = -1;

    /**
     * {@inheritDoc}
     */
    @Override
    public Set<ContentType> contentTypes() {
        return Set.of(ContentType.APPLICATION_FORM_URLENCODED, ContentType.MULTIPART_FORM_DATA);
    }

    /**
     * 解析表单请求体：请求体分块在本调用内逐块喂入解码器增量解码，收齐后普通字段与上传文件段一次归档，
     * 产出的内容对象不再携带请求头引用，构造返回后调用方可立即释放请求头。
     *
     * @param head           表单请求头，不能为空；Content-Type 非表单类型时拒绝
     * @param body           表单请求体分块流，不能为空；字段解码失败时拒绝
     * @param defaultCharset 请求头未声明 charset 时的缺省解码编码，不能为空
     * @return urlencoded 请求产出 {@link FormRequestMessage.FormData}，
     *         multipart 请求产出 {@link FormRequestMessage.MultipartFormData}
     * @throws NullPointerException  当任一参数为 {@code null} 时抛出
     * @throws RequestParseException 当 Content-Type 不是 {@code application/x-www-form-urlencoded}
     *                               或 {@code multipart/form-data}，或字段解码失败时抛出
     */
    @Override
    public Object parse(HttpRequest head, Flux<ByteBuf> body, Charset defaultCharset) {
        Objects.requireNonNull(head, "head can not be null");
        Objects.requireNonNull(body, "body can not be null");
        Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        String mimeType = HttpRequestHelper.getContentType(head);
        boolean multipart = HttpHeaderValues.MULTIPART_FORM_DATA.contentEqualsIgnoreCase(mimeType);
        if (!multipart && !HttpHeaderValues.APPLICATION_X_WWW_FORM_URLENCODED.contentEqualsIgnoreCase(mimeType)) {
            throw new RequestParseException("contentType is not application/x-www-form-urlencoded or multipart/form-data",
                    StatusLine.UNSUPPORTED_MEDIA_TYPE);
        }
        // 判定一次的解码字符集同时传给数据工厂与解码器：工厂缺省为 UTF-8，
        // 若不显式传入，属性取值会把非 UTF-8 请求体按 UTF-8 解出乱码
        Charset charset = HttpRequestHelper.getRequestCharset(head, defaultCharset);
        DefaultHttpDataFactory factory = new DefaultHttpDataFactory(Integer.MAX_VALUE, charset);
        // 解码器只收不含体的请求头视图：头消息自带请求体时（整块请求作为头到达），
        // 以头本身构造会在构造期把体解码一遍，与随后逐块喂入的同一份体重复
        HttpRequest headOnly = new DefaultHttpRequest(
                head.protocolVersion(), head.method(), head.uri(), head.headers());
        HttpPostRequestDecoder decoder;
        try {
            decoder = new HttpPostRequestDecoder(factory, headOnly, charset,
                    MAX_FORM_FIELDS, FIELD_BUFFER_LIMIT_DISABLED);
        } catch (RuntimeException | Error ex) {
            // 解码器未建成：无法接管其生命周期，交工厂清掉已登记的残留数据
            factory.cleanRequestHttpDatas(headOnly);
            throw ex;
        }
        Map<String, List<String>> params = new HashMap<>();
        Map<String, List<MultipartFile>> files = new HashMap<>();
        try {
            // 逐块喂入：解码器在 offer 内自行拷贝字节，包装块用毕即释放，不随内容对象留存
            for (byte[] chunk : HttpBodyConsumer.chunks(body)) {
                DefaultHttpContent content = new DefaultHttpContent(Unpooled.wrappedBuffer(chunk));
                try {
                    decoder.offer(content);
                } finally {
                    content.release();
                }
            }
            // 终止块告知解码器请求体已收齐：未收齐时取字段列表会被解码器拒绝
            decoder.offer(LastHttpContent.EMPTY_LAST_CONTENT);
            for (InterfaceHttpData httpData : decoder.getBodyHttpDatas()) {
                if (httpData instanceof Attribute attribute) {
                    String name = attribute.getName();
                    String value;
                    try {
                        value = attribute.getValue();
                        if (name == null || name.isBlank()) {
                            log.error("Empty name found in form attribute, key: {}, value: {}", name, value);
                            continue;
                        }
                    } catch (IOException e) {
                        log.error("Failed to parse form data", e);
                        throw new RequestParseException("Failed to parse request body", StatusLine.BAD_REQUEST);
                    }
                    params.computeIfAbsent(name, k -> new ArrayList<>(1)).add(value);
                } else if (httpData instanceof FileUpload fileUpload) {
                    String name = fileUpload.getName();
                    if (name == null || name.isBlank()) {
                        log.error("Empty name found in file upload, name: {}", name);
                    }
                    files.computeIfAbsent(name, k -> new ArrayList<>(1)).add(new FormRequestMessage.FormFile(fileUpload));
                }
            }
        } catch (RuntimeException | Error ex) {
            // 喂入或归档中途失败：数据体已归解码器持有，销毁后再传播，不留悬挂资源
            decoder.destroy();
            throw ex;
        }
        if (multipart) {
            // 上传数据体（直接内存或磁盘临时文件）归解码器持有，随内容对象移交，由其 close 释放
            return new FormRequestMessage.MultipartFormData(params, files, decoder);
        }
        // 普通表单字段取值均为堆上字符串，解码器当场销毁，产出对象无关闭义务
        decoder.destroy();
        return new FormRequestMessage.FormData(params);
    }
}
