package top.turboweb.http.orchestrator.parser.v2;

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
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.MultipartFile;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.orchestrator.parser.HttpRequestHelper;
import top.turboweb.http.request.FormRequestMessage;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 表单内容解析器：按请求持有解码状态，承接 {@code application/x-www-form-urlencoded} 与
 * {@code multipart/form-data} 请求体，产出 {@link FormRequestMessage.FormData}；
 * 多部分请求体产出其子类 {@link FormRequestMessage.MultipartFormData}。
 *
 * <p><b>资源归属：</b>解码器及其归档的上传数据体（直接内存与磁盘临时文件）由本解析器独占持有，
 * 产出的内容对象只是数据视图、不背负释放义务；调用方在请求处理结束或提前终止时调用
 * {@link #destroy()} 统一销毁。销毁后内容视图失效，对其继续访问的后果由调用方承担。</p>
 *
 * <p><b>线程分工：</b>{@link #offer(ByteBuf)} 在交付线程上只把分块拷贝为堆上字节并入队，
 * 不触碰解码器；解码器的喂入、字段归档与销毁全部在卸载线程上执行。卸载执行器为多线程池、
 * 提交不保证顺序，故以「队列加排空标志」串行化：同一时刻至多一个排空任务持有解码器。</p>
 *
 * <p><b>背压：</b>{@code offer} 返回本块喂入解码器的凭据，交付方据此续订下一块。
 * 同时等待的分块数即为队列积压的上界，由交付方的需求量决定。</p>
 *
 * <p><b>取内容：</b>{@link #parse()} 标记输入结束并返回内容凭据，本调用不阻塞；
 * 凭据在卸载侧把剩余分块喂完并归档后落定，阻塞等待凭据须在允许阻塞的线程上进行。</p>
 *
 * <p><b>销毁：</b>{@link #destroy()} 返回销毁完成凭据，幂等且线程安全，任意时刻可调。
 * 无在飞排空任务时就地销毁解码器并以取消原因落定全部在途凭据；有在飞任务时委托该任务
 * 在锁内观察到销毁请求后执行同一套收尾，避免与喂入并发使用解码器。失败与拒绝路径
 * 复用同一幂等销毁，不使取内容方或续订方永等。</p>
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

    /** 本次请求的表单解码器，只由排空任务在卸载线程上使用，销毁经销毁闩保证仅一次 */
    private final HttpPostRequestDecoder decoder;

    /** 请求体是否为多部分表单：决定产出内容类型 */
    private final boolean multipart;

    /** 承载解码与销毁的卸载执行器 */
    private final MicroTaskExecutor offloadExecutor;

    /**
     * 收集状态锁：只护队列与下列标志，临界区内不做解码与 IO。
     * 取内容、交付与销毁可能运行在虚拟线程上，故用可重入锁而非内置锁，等待锁时不钉住载体线程。
     */
    private final ReentrantLock lock = new ReentrantLock();

    /** 待喂入的分块：offer 内拷贝入队，排空任务按到达顺序取出并逐块落定消化凭据 */
    private final Deque<Pending> queue = new ArrayDeque<>();

    /** 排空标志：为真表示已有任务持有解码器，或解析已终结，二者都不再提交新任务 */
    private boolean draining;

    /** 输入结束标志：parse 置位，排空任务据此在队列排空后进入收尾 */
    private boolean inputEnded;

    /** 终结标志：排空任务已收尾或拒绝已落定，此后不再有解码器使用，销毁可就地执行 */
    private boolean finished;

    /** 首个失败原因：置位后不再收集分块，收尾时销毁解码器并以此失败落定 */
    private Throwable failure;

    /** 销毁请求标志：置位后不再收集分块，在飞排空任务据此转入销毁收尾 */
    private boolean destroyRequested;

    /** 销毁闩：解码器已销毁后置位，保证 decoder.destroy 至多执行一次 */
    private boolean destroyed;

    /** 销毁取消原因：首次请求销毁时建立，在途凭据以此异常落定 */
    private Throwable destroyCause;

    /** 内容落定凭据：卸载侧收尾时落定，parse 原样返回，由调用方等待或组合 */
    private final CompletableFuture<Object> result = new CompletableFuture<>();

    /** 销毁完成凭据：解码器销毁且在途凭据落定后完成，destroy 原样返回，重复调用共用 */
    private final CompletableFuture<Void> destroySignal = new CompletableFuture<>();

    /**
     * 建立本次请求的表单解析器：判定内容类型与解码字符集，并装配解码器。
     *
     * @param head            表单请求头，不能为 {@code null}；Content-Type 非表单类型时拒绝，请求体不从此取
     * @param defaultCharset  请求头未声明 charset 时的缺省解码编码，不能为 {@code null}
     * @param offloadExecutor 承载解码与销毁的卸载执行器，不能为 {@code null}
     * @param minSize         上传段与长字段转磁盘驻留的字节阈值，大于 0
     * @throws NullPointerException  当 {@code head}、{@code defaultCharset} 或 {@code offloadExecutor} 为 {@code null} 时抛出
     * @throws RequestParseException 当 Content-Type 不是表单类型时抛出
     */
    FormContentParser(HttpRequest head, Charset defaultCharset, MicroTaskExecutor offloadExecutor, long minSize) {
        Objects.requireNonNull(head, "head can not be null");
        Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        this.offloadExecutor = Objects.requireNonNull(offloadExecutor, "offloadExecutor can not be null");
        String mimeType = HttpRequestHelper.getContentType(head);
        this.multipart = HttpHeaderValues.MULTIPART_FORM_DATA.contentEqualsIgnoreCase(mimeType);
        if (!multipart && !HttpHeaderValues.APPLICATION_X_WWW_FORM_URLENCODED.contentEqualsIgnoreCase(mimeType)) {
            throw new RequestParseException("contentType is not application/x-www-form-urlencoded or multipart/form-data",
                    StatusLine.UNSUPPORTED_MEDIA_TYPE);
        }
        // 判定一次的解码字符集同时传给数据工厂与解码器：工厂缺省为 UTF-8，
        // 若不显式传入，属性取值会把非 UTF-8 请求体按 UTF-8 解出乱码
        Charset charset = HttpRequestHelper.getRequestCharset(head, defaultCharset);
        DefaultHttpDataFactory factory = new DefaultHttpDataFactory(minSize, charset);
        // 解码器只收不含体的请求头视图：头消息自带请求体时（整块请求作为头到达），
        // 以头本身构造会在构造期把体解码一遍，与随后逐块喂入的同一份体重复
        HttpRequest headOnly = new DefaultHttpRequest(
                head.protocolVersion(), head.method(), head.uri(), head.headers());
        try {
            this.decoder = new HttpPostRequestDecoder(factory, headOnly, charset,
                    MAX_FORM_FIELDS, FIELD_BUFFER_LIMIT_DISABLED);
        } catch (RuntimeException | Error ex) {
            // 解码器未建成：无法接管其生命周期，交工厂清掉已登记的残留数据
            factory.cleanRequestHttpDatas(headOnly);
            throw ex;
        }
    }

    /**
     * 收取一个请求体分块：在借用窗口内拷贝字节后入队，解码留给卸载线程。
     * <p>解析已销毁或已失败时不再收集，凭据以相应原因异常完成；输入已结束后到达的分块同样不收集，
     * 凭据立即完成。各情形下分块都原样留给交付方释放。</p>
     *
     * @param chunk 请求体分块，不能为 {@code null}
     * @return 本块喂入解码器后完成的凭据；解析已销毁时以取消原因、已失败时以失败原因、卸载未受理时以拒绝原因异常完成
     * @throws NullPointerException 当 {@code chunk} 为 {@code null} 时抛出
     */
    @Override
    public CompletableFuture<Void> offer(ByteBuf chunk) {
        Objects.requireNonNull(chunk, "chunk can not be null");
        byte[] copy = new byte[chunk.readableBytes()];
        chunk.getBytes(chunk.readerIndex(), copy);
        CompletableFuture<Void> signal = new CompletableFuture<>();
        boolean submit;
        lock.lock();
        try {
            if (destroyRequested) {
                signal.completeExceptionally(destroyCause);
                return signal;
            }
            if (failure != null) {
                signal.completeExceptionally(failure);
                return signal;
            }
            if (inputEnded) {
                signal.complete(null);
                return signal;
            }
            queue.addLast(new Pending(copy, signal));
            submit = !draining;
            draining = true;
        } finally {
            lock.unlock();
        }
        if (submit) {
            submitDrain();
        }
        return signal;
    }

    /**
     * 取表单内容凭据：标记输入结束，返回卸载侧收尾时落定的凭据，本调用不阻塞。
     * <p>剩余分块喂完并归档后凭据正常完成；解析失败时以失败原因异常完成，不产出半成品内容。
     * 已请求销毁时不再提交排空任务，返回已以取消原因异常落定的凭据。
     * 重复调用返回同一凭据，不重复收尾。</p>
     *
     * @return 内容凭据：urlencoded 请求落定 {@link FormRequestMessage.FormData}，
     *         multipart 请求落定 {@link FormRequestMessage.MultipartFormData}；
     *         字段解码失败、卸载任务未获受理或已请求销毁时以相应原因异常完成
     */
    @Override
    public CompletableFuture<Object> parse() {
        boolean submit;
        lock.lock();
        try {
            inputEnded = true;
            if (destroyRequested) {
                return result;
            }
            submit = !draining;
            draining = true;
        } finally {
            lock.unlock();
        }
        if (submit) {
            submitDrain();
        }
        return result;
    }

    /**
     * 销毁解析器持有的资源：销毁解码器并回收其归档的全部上传数据体（直接内存与磁盘临时文件），
     * 以取消原因落定全部在途凭据（在队分块凭据与内容凭据），返回销毁完成凭据。
     * <p>幂等且线程安全，任意时刻可调：无在飞排空任务时就地销毁；有在飞任务时委托该任务
     * 在锁内观察到销毁请求后执行销毁，避免与喂入并发使用解码器，凭据在销毁实际完成后落定。
     * 重复调用返回同一凭据。销毁后内容视图失效，offer 与 parse 不再收集或收尾。</p>
     *
     * @return 销毁完成凭据，不为 {@code null}；解码器销毁且在途凭据落定后正常完成
     */
    @Override
    public CompletableFuture<Void> destroy() {
        boolean doDestroy;
        lock.lock();
        try {
            if (destroyRequested) {
                return destroySignal;
            }
            destroyRequested = true;
            destroyCause = new CancellationException("form content parser destroyed");
            if (draining && !finished) {
                // 有在飞排空任务持有解码器：委托其在锁内观察到销毁请求后收尾并落定凭据
                return destroySignal;
            }
            // 走到这里即无在飞任务：队列非空必有在飞任务且未终结，故此时队列必空，无残块可清理
            doDestroy = !destroyed;
            destroyed = true;
            finished = true;
        } finally {
            lock.unlock();
        }
        if (doDestroy) {
            decoder.destroy();
        }
        result.completeExceptionally(destroyCause);
        destroySignal.complete(null);
        return destroySignal;
    }

    /**
     * 提交排空任务：未获受理时就地失败收尾，避免取内容方等待一个不会运行的任务。
     */
    private void submitDrain() {
        offloadExecutor.submit(this::drain, signal -> {
            if (signal.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT) {
                offloadRejected();
            }
        });
    }

    /**
     * 卸载未受理的收尾：此时无排空任务持有解码器，就地销毁并落定失败。
     * <p>在队分块的凭据一并异常落定，交付方不会等待一个不会运行的任务。
     * 销毁在提交线程上执行，是拒绝路径的例外：正常路径的销毁一律在卸载线程。</p>
     */
    private void offloadRejected() {
        RequestParseException cause = new RequestParseException(
                "form body parsing task is not accepted", StatusLine.SERVICE_UNAVAILABLE);
        boolean doDestroy;
        List<Pending> abandoned;
        lock.lock();
        try {
            if (failure != null || finished) {
                return;
            }
            failure = cause;
            doDestroy = !destroyed;
            destroyed = true;
            finished = true;
            abandoned = List.copyOf(queue);
            queue.clear();
        } finally {
            lock.unlock();
        }
        if (doDestroy) {
            decoder.destroy();
        }
        settle(abandoned, cause);
        result.completeExceptionally(cause);
        destroySignal.complete(null);
    }

    /**
     * 排空任务：在卸载线程上按到达顺序喂入分块，每喂完一块落定该块的消化凭据，
     * 队列排空且输入结束后归档内容。
     * <p>失败、销毁与归档同样在本任务内串行执行，不与在飞的喂入并发使用解码器；
     * 失败或销毁时残块凭据一并异常落定。</p>
     */
    private void drain() {
        while (true) {
            Pending pending;
            lock.lock();
            try {
                if (destroyRequested || failure != null) {
                    break;
                }
                if (!queue.isEmpty()) {
                    pending = queue.poll();
                } else if (!inputEnded) {
                    // 输入未到齐且无待喂分块：让出解码器，后续分块到达时再提交
                    draining = false;
                    return;
                } else {
                    break;
                }
            } finally {
                lock.unlock();
            }
            try {
                feed(pending.bytes());
                pending.signal().complete(null);
            } catch (RuntimeException | Error ex) {
                lock.lock();
                try {
                    failure = ex;
                } finally {
                    lock.unlock();
                }
                pending.signal().completeExceptionally(ex);
            }
        }
        finalizeDrain();
    }

    /**
     * 排空收尾：按销毁请求、失败、成功的优先级落定内容凭据并销毁解码器。
     * <p>成功归档期间解码器仍在使用，终结标志在归档完成后才置位，使并发销毁在此期间委托本任务；
     * 归档完成后复查销毁请求，命中则就地销毁，杜绝「委托落空」的漏销毁。</p>
     */
    private void finalizeDrain() {
        Throwable cause;
        boolean doDestroy;
        List<Pending> abandoned;
        lock.lock();
        try {
            if (destroyRequested) {
                cause = destroyCause;
                doDestroy = !destroyed;
                destroyed = true;
            } else if (failure != null) {
                cause = failure;
                doDestroy = !destroyed;
                destroyed = true;
            } else {
                cause = null;
                doDestroy = false;
            }
            abandoned = List.copyOf(queue);
            queue.clear();
        } finally {
            lock.unlock();
        }
        if (cause != null) {
            if (doDestroy) {
                decoder.destroy();
            }
            settle(abandoned, cause);
            result.completeExceptionally(cause);
            lock.lock();
            try {
                finished = true;
            } finally {
                lock.unlock();
            }
            destroySignal.complete(null);
            return;
        }
        Object content;
        try {
            // 终止块告知解码器请求体已收齐：未收齐时取字段列表会被解码器拒绝
            decoder.offer(LastHttpContent.EMPTY_LAST_CONTENT);
            content = archive();
        } catch (RuntimeException | Error ex) {
            lock.lock();
            try {
                destroyed = true;
                finished = true;
            } finally {
                lock.unlock();
            }
            decoder.destroy();
            result.completeExceptionally(ex);
            destroySignal.complete(null);
            return;
        }
        boolean destroyNow;
        lock.lock();
        try {
            finished = true;
            destroyNow = destroyRequested && !destroyed;
            if (destroyNow) {
                destroyed = true;
            }
        } finally {
            lock.unlock();
        }
        result.complete(content);
        if (destroyNow) {
            decoder.destroy();
            destroySignal.complete(null);
        }
    }

    /**
     * 喂入一个分块：解码器在 offer 内自行拷贝字节，包装块用毕即释放。
     *
     * @param chunk 分块字节，不为 {@code null}
     */
    private void feed(byte[] chunk) {
        DefaultHttpContent content = new DefaultHttpContent(Unpooled.wrappedBuffer(chunk));
        try {
            decoder.offer(content);
        } finally {
            content.release();
        }
    }

    /**
     * 归档解码产出：普通字段归参数表，上传段归文件表。
     * <p>产出的内容对象只是数据视图，不持有解码器、不背负释放义务；上传数据体仍归本解析器的
     * 解码器持有，由 {@link #destroy()} 统一销毁。普通表单字段均为堆上字符串。</p>
     *
     * @return 本次请求的表单内容对象
     */
    private Object archive() {
        Map<String, List<String>> params = new HashMap<>();
        Map<String, List<MultipartFile>> files = new HashMap<>();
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
        if (multipart) {
            return new FormRequestMessage.MultipartFormData(params, files);
        }
        return new FormRequestMessage.FormData(params);
    }

    /**
     * 以同一原因异常落定一批在队分块的消化凭据。
     *
     * @param abandoned 待落定的在队分块
     * @param cause     异常落定的原因
     */
    private static void settle(List<Pending> abandoned, Throwable cause) {
        for (Pending pending : abandoned) {
            pending.signal().completeExceptionally(cause);
        }
    }

    /**
     * 待喂入的分块：字节副本与本块的消化凭据。
     *
     * @param bytes  在交付线程上拷出的分块字节
     * @param signal 本块喂入解码器后正常落定、喂入失败或解析销毁时异常落定的凭据
     */
    private record Pending(byte[] bytes, CompletableFuture<Void> signal) {
    }
}