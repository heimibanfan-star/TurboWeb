package top.turboweb.http.orchestrator.writer;

import top.turboweb.http.connection.HttpConnection;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.ContentType;
import top.turboweb.http.core.message.HttpResponseMessage;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.orchestrator.ExceptionMessageHelper;
import top.turboweb.server.application.ResourceProvider;

import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

/**
 * 响应消息写出器：按消息类型与订阅声明选择写出方，
 * 把一条响应消息异步写出到一条连接上，写出结果经 {@link MessageWriteHandler.Callback} 上报。
 * <p>
 * 选择按 Content-Type 门禁与三个区间次序路由：
 * 门禁为消息头完备性——响应消息未携带 {@code Content-Type} 时等同找不到处理器，降级写出报错页；
 * 已携带但为文本类声明（text 前缀或 application/json）且缺 charset 段时，
 * 以装配期判定的兜底字符集补写 charset 参数，保证下游按声明即可取得正文编码；
 * 区间一为字节消息直认——{@link ByteResponseMessage} 为 final 类，类型按字面判定，
 * 命中即由本写出器的字节写出方法写出；
 * 区间二为订阅声明匹配——消息实现 {@link WriteHandlerSubscribe} 且声明了订阅者类型时，
 * 先查内置策略组，未命中再查自定义策略组；
 * 区间三为降级写出——其余消息（未实现订阅声明、未声明订阅者类型，
 * 或声明了写出职责但两级策略组均未登记对应处理器）一律等同找不到处理器，
 * 生成一条携带 500 HTML 报错页的 {@link ByteResponseMessage} 交字节写出方法写出，
 * 保证响应链不会中断；降级消息继承原响应的非实体消息头（如 CORS 声明），
 * 描述原消息体的实体头（内容类型、长度、编码与传输编码）不继承。
 * </p>
 * <p>
 * HEAD 响应经 {@link #writeHead} 写出：路由与降级规则同常规写出，消息体不写出；
 * 字节消息保留其声明的 Content-Length，流式与 SSE 消息只写首部与结束标记，不订阅事件流。
 * </p>
 * <p>
 * 分发阶段（路由选择、写出方法的同步执行部分与写出处理器入口）同步抛出异常时，
 * 本类关闭通道并以 FINISHED 向回调上报失败：失败后响应帧序不可信，
 * 关闭通道防止半截响应与后续响应在连接复用时交错。
 * 异步写出的结果由各写出方法的完成回调关闭通道并上报，不经本类的同步兜底；
 * 写出处理器对自身回调的上报次数负责，处理器先上报再同步抛出时，
 * 兜底上报与处理器上报叠加。
 * </p>
 * <p>
 * 构造期把传入的自定义处理器按具体类收集为不可变登记表：
 * 内置处理器类拒登，同一处理器类重复登记拒登，列表或元素为 null 拒登。
 * 内置策略组与自定义策略组的全部处理器在 final 字段赋值之前完成初始化注入，
 * 保证经对象发布可见的处理器均已完成初始化。
 * </p>
 */
public class ResponseMessageWriter {

    /** Content-Length 头名 */
    private static final String CONTENT_LENGTH = "Content-Length";
    /** Content-Type 头名 */
    private static final String CONTENT_TYPE = "Content-Type";
    /** Transfer-Encoding 头名：流式分块传输声明，与定长写出互斥 */
    private static final String TRANSFER_ENCODING = "Transfer-Encoding";
    /** 实体头名集合：描述原消息体的头，降级报错页更换消息体后不再成立，不继承，头名匹配大小写不敏感 */
    private static final List<String> ENTITY_HEADERS =
            List.of("Content-Type", "Content-Length", "Content-Encoding", "Transfer-Encoding");

    /**
     * 内置策略组：订阅者类型到处理器实例，构造期一次登记、不可变。
     */
    private final Map<Class<? extends MessageWriteHandler>, MessageWriteHandler> builtinHandlers;
    /**
     * 自定义策略组：订阅者类型到处理器实例，构造期由传入列表收集为不可变表；
     * 内置策略组未命中时按该表认领消息写出。
     */
    private final Map<Class<? extends MessageWriteHandler>, MessageWriteHandler> customerHandlers;

    /**
     * 构造响应消息写出器。
     * <p>
     * 自定义表与处理器初始化先在局部变量上完成，再统一赋值 final 字段
     * （发布安全：final 字段随对象发布可见时，处理器已初始化完毕）。
     *
     * @param resourceProvider 资源提供者，经 init 交给全部处理器按需取用内置资源，不能为null
     * @param customerHandlers 自定义处理器列表，按处理器具体类登记为不可变表，
     *                         不能为null、元素不能为null
     * @throws NullPointerException     资源提供者或列表为null、列表元素为null
     * @throws IllegalArgumentException 列表含内置处理器类
     * @throws IllegalStateException    同一处理器类在列表中出现多次
     */
    public ResponseMessageWriter(ResourceProvider resourceProvider, List<MessageWriteHandler> customerHandlers) {
        Objects.requireNonNull(resourceProvider, "The resource provider must not be null");
        Objects.requireNonNull(customerHandlers, "The custom handler list must not be null");
        // 全部初始化（建表、校验、注入资源提供者）先在局部变量上完成，后赋值 final 字段
        Map<Class<? extends MessageWriteHandler>, MessageWriteHandler> builtinTable =
                Map.of(StreamMessageWriteHandler.class, new StreamMessageWriteHandler(),
                        SseMessageWriteHandler.class, new SseMessageWriteHandler());
        Map<Class<? extends MessageWriteHandler>, MessageWriteHandler> customerTable =
                collectCustomerTable(customerHandlers, builtinTable.keySet());
        Stream.concat(builtinTable.values().stream(), customerTable.values().stream())
                .forEach(handler -> handler.init(resourceProvider));
        this.builtinHandlers = builtinTable;
        this.customerHandlers = customerTable;
    }

    /**
     * 把自定义处理器列表按处理器具体类收集为不可变登记表。
     *
     * @param customerHandlers 自定义处理器列表，元素不能为null
     * @param builtinTypes     内置处理器类集合，命中即拒登
     * @return 处理器具体类到实例的不可变表
     * @throws NullPointerException     列表元素为null
     * @throws IllegalArgumentException 处理器类为内置类型
     * @throws IllegalStateException    同一处理器类出现多次
     */
    private static Map<Class<? extends MessageWriteHandler>, MessageWriteHandler> collectCustomerTable(
            List<MessageWriteHandler> customerHandlers, Set<Class<? extends MessageWriteHandler>> builtinTypes) {
        Map<Class<? extends MessageWriteHandler>, MessageWriteHandler> table = new LinkedHashMap<>();
        for (MessageWriteHandler handler : customerHandlers) {
            Objects.requireNonNull(handler, "The message write handler must not be null");
            Class<? extends MessageWriteHandler> handlerType = handler.getClass();
            if (builtinTypes.contains(handlerType)) {
                throw new IllegalArgumentException("Can not register a built-in message write handler: " + handlerType.getName());
            }
            if (table.putIfAbsent(handlerType, handler) != null) {
                throw new IllegalStateException("Duplicate message write handler registration: " + handlerType.getName());
            }
        }
        return Map.copyOf(table);
    }

    /**
     * 选择写出方并写出响应消息。
     * <p>
     * 路由次序：消息未携带 Content-Type 时等同找不到处理器，降级写出报错页；
     * 文本类 Content-Type 声明缺 charset 段时先以兜底字符集补写 charset 参数，再按
     * 字节消息直认落区间一，由字节写出方法写出；
     * 实现 {@link WriteHandlerSubscribe} 且声明了订阅者类型的消息按声明类型
     * 先查内置策略组、未命中查自定义策略组，落区间二；
     * 其余消息一律等同找不到处理器，落区间三降级写出报错页。
     * </p>
     *
     * @param connection     目标连接，提供写出通道
     * @param message        待写出的响应消息
     * @param callback       写出回调，报告本轮写出的唯一结果，不能为 {@code null}
     * @param defaultCharset 兜底字符集，文本类 Content-Type 声明缺 charset 段时补写用，不能为 {@code null}
     */
    public void write(HttpConnection connection, HttpResponseMessage<?> message, MessageWriteHandler.Callback callback,
                      Charset defaultCharset) {
        write(connection, message, callback, defaultCharset, false);
    }

    /**
     * 写出 HEAD 响应：状态行与消息头按常规写出的同一套规则处理，响应体不写出。
     * <p>
     * 消息未携带 Content-Type 或找不到写出处理器时，仍先按常规写出降级为报错页，
     * 只抑制报错页的消息体，保证 HEAD 与等价 GET 的状态行与消息头一致；
     * 字节消息不写消息体，Content-Length 保留其已声明值或按完整消息体长度补齐；
     * 流式与 SSE 消息只写首部与结束标记，不订阅事件流。
     * </p>
     *
     * @param connection     目标连接，提供写出通道
     * @param message        待写出的响应消息
     * @param callback       写出回调，报告本轮写出的唯一结果，不能为 {@code null}
     * @param defaultCharset 兜底字符集，文本类 Content-Type 声明缺 charset 段时补写用，不能为 {@code null}
     */
    public void writeHead(HttpConnection connection, HttpResponseMessage<?> message, MessageWriteHandler.Callback callback,
                          Charset defaultCharset) {
        write(connection, message, callback, defaultCharset, true);
    }

    /**
     * 写出入口：分发阶段的同步异常在此统一兜底——路由选择、写出方法的同步执行部分
     * 或写出处理器入口同步抛出时，先关闭通道再以 FINISHED 上报失败；
     * 失败后帧序不可信，关闭防止半截响应与后续响应在连接复用时交错。
     *
     * @param connection     目标连接，提供写出通道
     * @param message        待写出的响应消息
     * @param callback       写出回调，报告本轮写出的结果，不能为 {@code null}
     * @param defaultCharset 兜底字符集，不能为 {@code null}
     * @param suppressBody   是否抑制消息体写出
     */
    private void write(HttpConnection connection, HttpResponseMessage<?> message, MessageWriteHandler.Callback callback,
                       Charset defaultCharset, boolean suppressBody) {
        try {
            doWrite(connection, message, callback, defaultCharset, suppressBody);
        } catch (Throwable e) {
            // 分发阶段同步失败：帧序不可信，关闭通道让定序处理器释放后续缓冲，再上报失败
            try {
                connection.close();
            } catch (Throwable closeFailure) {
                e.addSuppressed(closeFailure);
            }
            callback.onFinally(e, MessageWriteHandler.CallbackType.FINISHED);
        }
    }

    /**
     * 选择写出方并写出响应消息：路由次序与降级规则不受抑制标志影响，
     * 抑制标志为 true 时消息体不写出，只写首部与结束标记。
     *
     * @param connection     目标连接，提供写出通道
     * @param message        待写出的响应消息
     * @param callback       写出回调，报告本轮写出的唯一结果，不能为 {@code null}
     * @param defaultCharset 兜底字符集，不能为 {@code null}
     * @param suppressBody   是否抑制消息体写出
     */
    private void doWrite(HttpConnection connection, HttpResponseMessage<?> message, MessageWriteHandler.Callback callback,
                         Charset defaultCharset, boolean suppressBody) {
        Objects.requireNonNull(defaultCharset, "The default charset must not be null");
        if (!message.headers().contains(CONTENT_TYPE)) {
            // 响应未携带 Content-Type：等同找不到处理器，降级写出报错页
            writeByteMessage(connection, errorPageFallback(message, ExceptionMessageHelper.missingContentTypeMessage()),
                    callback, suppressBody);
            return;
        }
        supplementDefaultCharset(message, defaultCharset);
        if (message instanceof ByteResponseMessage byteMessage) {
            writeByteMessage(connection, byteMessage, callback, suppressBody);
            return;
        }
        MessageWriteHandler handler = null;
        if (message instanceof WriteHandlerSubscribe subscribe && subscribe.subscriber() != null) {
            // 获取消息声明的订阅者类型
            Class<? extends MessageWriteHandler> subscriberType = subscribe.subscriber();
            handler = builtinHandlers.get(subscriberType);
            if (handler == null) {
                handler = customerHandlers.get(subscriberType);
            }
        }
        if (handler == null) {
            // 其余消息一律等同找不到处理器：降级写出报错页
            writeByteMessage(connection, errorPageFallback(message, ExceptionMessageHelper.unsupportedWriteHandlerMessage()),
                    callback, suppressBody);
            return;
        }
        if (suppressBody) {
            // 抑制写出不进入消息声明的写出处理器：流式与 SSE 的消息体不订阅，只写首部与结束标记
            writeHeadOnly(connection, message, callback);
            return;
        }
        handler.write(connection, message, callback);
    }

    /**
     * 字节写出方法：把字节响应消息持有的字节数组按入参原样写出，
     * 经连接的消息头、消息体与结束标记三步写出，写出结果经回调恰好上报一次。
     * <p>
     * 消息头中未携带 {@code Content-Length} 时按消息体长度补齐，已携带时不覆写；
     * 分块传输声明与定长写出互斥，已携带的 {@code Transfer-Encoding} 头在写出前剔除；
     * 消息体为空数组或抑制标志为 true 时跳过消息体写出，仍写出结束标记；
     * 异步写出失败先关闭通道再经回调以 FINISHED 上报：
     * 失败后响应帧序已残缺，关闭通道防止半截响应与后续响应在连接复用时交错，失败链不再写结束标记。
     * 同步抛出不由本方法处理，交由写出入口兜底关闭通道并上报。
     * </p>
     *
     * @param connection   目标连接，提供写出通道
     * @param message      待写出的字节响应消息
     * @param callback     写出回调，报告本轮写出的结果
     * @param suppressBody 是否抑制消息体写出
     */
    private void writeByteMessage(HttpConnection connection, ByteResponseMessage message, MessageWriteHandler.Callback callback,
                                  boolean suppressBody) {
        byte[] content = Optional.ofNullable(message.content()).orElse(new byte[0]);
        if (!message.headers().contains(CONTENT_LENGTH)) {
            message.headers().set(CONTENT_LENGTH, String.valueOf(content.length));
        }
        message.headers().remove(TRANSFER_ENCODING);
        connection.writeHeaders(message.statusLine(), message.headers().asMap())
                .thenCompose(v -> suppressBody || content.length == 0
                        ? CompletableFuture.<Void>completedFuture(null)
                        : connection.write(content))
                .thenCompose(v -> connection.finishWrite())
                .whenComplete((v, e) -> {
                    if (e != null) {
                        // 写出失败帧序已残缺，先关闭通道防连接复用时半截响应与后续响应交错，再上报失败
                        connection.close();
                    }
                    callback.onFinally(
                            e instanceof CompletionException completion ? completion.getCause() : e,
                            MessageWriteHandler.CallbackType.FINISHED);
                });
    }

    /**
     * 只写首部的写出方法：写出状态行与消息头后直接写出结束标记，不写出消息体。
     * <p>
     * 传输编码声明与无体响应互斥，写出前剔除；不补写 {@code Content-Length}——
     * 流式响应的完整长度未知，HEAD 响应以省略该头表达。
     * 异步写出失败先关闭通道再经回调以 FINISHED 上报，与字节写出同口径；
     * 同步抛出不由本方法处理，交由写出入口兜底。
     * </p>
     *
     * @param connection 目标连接，提供写出通道
     * @param message    待写出的响应消息
     * @param callback   写出回调，报告本轮写出的结果
     */
    private void writeHeadOnly(HttpConnection connection, HttpResponseMessage<?> message, MessageWriteHandler.Callback callback) {
        message.headers().remove(TRANSFER_ENCODING);
        connection.writeHeaders(message.statusLine(), message.headers().asMap())
                .thenCompose(v -> connection.finishWrite())
                .whenComplete((v, e) -> {
                    if (e != null) {
                        connection.close();
                    }
                    callback.onFinally(
                            e instanceof CompletionException completion ? completion.getCause() : e,
                            MessageWriteHandler.CallbackType.FINISHED);
                });
    }

    /**
     * 文本类 Content-Type 声明缺 charset 段时补写兜底字符集：
     * 媒体类型为 text 前缀或 application/json 且未声明 charset 时，在原取值后追加
     * charset 参数，取值为调用方传入的兜底字符集；已声明 charset（含取值非法或字符集
     * 不受支持）与非文本类的声明原样保留。
     *
     * @param message        待写出的响应消息
     * @param defaultCharset 兜底字符集，不能为 {@code null}
     */
    private static void supplementDefaultCharset(HttpResponseMessage<?> message, Charset defaultCharset) {
        String contentType = message.headers().get(CONTENT_TYPE);
        if (contentType == null || contentType.isBlank()) {
            return;
        }
        ContentType parsed;
        try {
            parsed = ContentType.parse(contentType);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            // charset 取值非法或当前 JVM 不支持：声明即责任，原样保留交由下游自行处理
            return;
        }
        if (parsed == null || parsed.getCharset() != null || !isTextual(parsed.getMimeType())) {
            return;
        }
        message.headers().set(CONTENT_TYPE, contentType + ";charset=" + defaultCharset.name());
    }

    /**
     * 判断媒体类型是否为文本类：text 前缀或 application/json。
     *
     * @param mimeType 媒体类型
     * @return 是文本类返回 true
     */
    private static boolean isTextual(String mimeType) {
        return mimeType.regionMatches(true, 0, "text/", 0, 5)
                || "application/json".equalsIgnoreCase(mimeType);
    }

    /**
     * 生成区间三降级用的字节响应消息：携带给定 500 HTML 报错页文本与配套响应头。
     * <p>
     * 原响应的消息头继承到降级消息（如 CORS 声明、Set-Cookie 需对报错页继续生效），
     * 描述原消息体的实体头除外——内容类型、长度、编码与传输编码不再描述报错页，
     * 内容类型与长度由降级消息按自身正文重设。
     * </p>
     *
     * @param original 触发降级的原响应消息
     * @param page     报错页文本，由异常信息 Helper 统一承载
     * @return 降级报错页字节响应消息
     */
    private ByteResponseMessage errorPageFallback(HttpResponseMessage<?> original, String page) {
        ByteResponseMessage fallback = new ByteResponseMessage(
                StatusLine.INTERNAL_SERVER_ERROR, page.getBytes(StandardCharsets.UTF_8));
        for (Map.Entry<String, List<String>> entry : original.headers().asMap().entrySet()) {
            if (isEntityHeader(entry.getKey())) {
                continue;
            }
            for (String value : entry.getValue()) {
                fallback.headers().add(entry.getKey(), value);
            }
        }
        fallback.headers().set(CONTENT_TYPE, "text/html;charset=utf-8");
        return fallback;
    }

    /**
     * 判断头名是否为实体头：实体头只对原消息体成立，降级报错页更换了消息体，此类头不继承。
     *
     * @param name 头名，大小写不敏感
     * @return 是实体头返回 true
     */
    private static boolean isEntityHeader(String name) {
        return ENTITY_HEADERS.stream().anyMatch(entity -> entity.equalsIgnoreCase(name));
    }
}
