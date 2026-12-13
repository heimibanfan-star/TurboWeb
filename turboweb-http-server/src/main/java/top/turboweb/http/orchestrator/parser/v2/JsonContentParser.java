package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import top.turboweb.concurrent.thread.MicroTaskExecutor;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.exception.RequestParseException;
import top.turboweb.http.orchestrator.parser.HttpRequestHelper;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/**
 * JSON 内容解析器：按请求持有收集状态，承接 {@code application/json} 请求体，
 * 产出 trim 后的 JSON 字符串；空白请求体补 {@code {}}，非空体去首尾空白后必须为
 * 花括号包裹的 JSON 对象，否则以 {@link RequestParseException} 落定内容凭据。
 *
 * <p><b>资源归属：</b>本解析器只持有堆上拷贝的请求体字节，无解码器、无直接内存、无磁盘资源；
 * 产出的内容对象是纯字符串，不背负释放义务。调用方在请求处理结束或提前终止时调用
 * {@link #destroy()} 丢弃已收集字节并落定在途凭据。</p>
 *
 * <p><b>线程分工：</b>{@link #offer(ByteBuf)} 在交付线程上只把分块拷贝为堆上字节并收集，
 * 消化凭据随拷贝完成即落定；全体积的拼接、解码与校验是收口后的一次性 CPU 工作，
 * 由 {@link #parse()} 提交到卸载执行器执行，不占用交付线程。</p>
 *
 * <p><b>背压：</b>{@code offer} 的消化凭据在拷贝完成后立即完成，交付方据此续订下一块；
 * 已收集字节随分块到达累积，其总量上界由交付方的需求量与请求体字节上限决定。</p>
 *
 * <p><b>取内容：</b>{@link #parse()} 标记输入结束并返回内容凭据，本调用不阻塞；
 * 凭据在卸载侧完成解码与校验后落定，阻塞等待凭据须在允许阻塞的线程上进行。
 * 跨分块的多字节字符按完整字节序列解码，不因分块边界截断。</p>
 *
 * <p><b>销毁：</b>{@link #destroy()} 返回销毁完成凭据，幂等且线程安全，任意时刻可调。
 * 无在飞解码任务时就地丢弃已收集字节并以取消原因落定内容凭据；有在飞任务时委托该任务
 * 在锁内观察到销毁请求后收尾，解码期间到达的销毁请求在收尾复查时命中，内容以取消原因落定。
 * 卸载未受理时就地失败收尾，不使取内容方等待一个不会运行的任务。</p>
 */
public class JsonContentParser implements HttpContentParser {

    /** 构造期判定一次的解码字符集：请求头声明优先，缺省回落装配期取值 */
    private final Charset charset;

    /** 承载全体积拼接、解码与校验的卸载执行器 */
    private final MicroTaskExecutor offloadExecutor;

    /**
     * 收集状态锁：只护分块列表与下列标志，拼接与解码在锁外执行。
     * 取内容、交付与销毁可能运行在虚拟线程上，故用可重入锁而非内置锁，等待锁时不钉住载体线程。
     */
    private final ReentrantLock lock = new ReentrantLock();

    /** 借用窗口内拷贝出的请求体分块，收尾时按到达顺序一次精确拼接 */
    private final List<byte[]> chunks = new ArrayList<>();

    /** 已收集分块的字节总数，供收尾时按精确长度分配拼接数组 */
    private long totalBytes;

    /** 输入结束标志：parse 置位，此后到达的分块不再收集，解码任务至多提交一次 */
    private boolean inputEnded;

    /** 终结标志：解码已收尾、拒绝已落定或销毁已清理，此后不再有在飞工作 */
    private boolean finished;

    /** 销毁请求标志：置位后不再收集分块，在飞解码任务据此转入销毁收尾 */
    private boolean destroyRequested;

    /** 销毁取消原因：首次请求销毁时建立，在途凭据以此异常落定 */
    private Throwable destroyCause;

    /** 内容落定凭据：卸载侧解码收尾时落定，parse 原样返回，由调用方等待或组合 */
    private final CompletableFuture<Object> result = new CompletableFuture<>();

    /** 销毁完成凭据：已收集字节丢弃且在途凭据落定后完成，destroy 原样返回，重复调用共用 */
    private final CompletableFuture<Void> destroySignal = new CompletableFuture<>();

    /**
     * 建立本次请求的 JSON 解析器：校验内容类型并判定解码字符集。
     *
     * @param head            JSON 请求头，不能为 {@code null}；Content-Type 非 JSON 时拒绝，请求体不从此取
     * @param defaultCharset  请求头未声明 charset 时的缺省解码编码，不能为 {@code null}
     * @param offloadExecutor 承载解码与校验的卸载执行器，不能为 {@code null}
     * @throws NullPointerException  当任一参数为 {@code null} 时抛出
     * @throws RequestParseException 当 Content-Type 不是 {@code application/json} 时抛出
     */
    JsonContentParser(HttpRequest head, Charset defaultCharset, MicroTaskExecutor offloadExecutor) {
        Objects.requireNonNull(head, "head can not be null");
        Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
        this.offloadExecutor = Objects.requireNonNull(offloadExecutor, "offloadExecutor can not be null");
        String mimeType = HttpRequestHelper.getContentType(head);
        if (!HttpHeaderValues.APPLICATION_JSON.contentEqualsIgnoreCase(mimeType)) {
            throw new RequestParseException("contentType is not application/json", StatusLine.UNSUPPORTED_MEDIA_TYPE);
        }
        this.charset = HttpRequestHelper.getRequestCharset(head, defaultCharset);
    }

    /**
     * 收取一个请求体分块：在借用窗口内拷贝字节并收集，消化凭据随拷贝完成即落定。
     * <p>解析已销毁时不再收集，凭据以取消原因异常完成；输入已结束后到达的分块同样不收集，
     * 凭据立即完成。各情形下分块都原样留给交付方释放。</p>
     *
     * @param chunk 请求体分块，不能为 {@code null}
     * @return 本块拷贝收集后完成的凭据；解析已销毁时以取消原因异常完成
     * @throws NullPointerException 当 {@code chunk} 为 {@code null} 时抛出
     */
    @Override
    public CompletableFuture<Void> offer(ByteBuf chunk) {
        Objects.requireNonNull(chunk, "chunk can not be null");
        byte[] copy = new byte[chunk.readableBytes()];
        chunk.getBytes(chunk.readerIndex(), copy);
        lock.lock();
        try {
            if (destroyRequested) {
                return CompletableFuture.failedFuture(destroyCause);
            }
            if (inputEnded) {
                return CompletableFuture.completedFuture(null);
            }
            chunks.add(copy);
            totalBytes += copy.length;
            return CompletableFuture.completedFuture(null);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取 JSON 内容凭据：标记输入结束，把拼接、解码与校验提交到卸载执行器，本调用不阻塞。
     * <p>重复调用返回同一凭据，不重复提交；已请求销毁时返回以取消原因落定的凭据，不再收尾。
     * 卸载未受理时凭据以拒绝原因异常完成。</p>
     *
     * @return 内容落定凭据，不为 {@code null}；正常完成时产出 trim 后的 JSON 字符串，
     *         空白请求体产出 {@code {}}；请求体非花括号包裹、卸载未受理或已请求销毁时以相应原因异常完成
     */
    @Override
    public CompletableFuture<Object> parse() {
        lock.lock();
        try {
            if (destroyRequested || inputEnded) {
                return result;
            }
            inputEnded = true;
        } finally {
            lock.unlock();
        }
        offloadExecutor.submit(this::decode, signal -> {
            if (signal.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT) {
                offloadRejected();
            }
        });
        return result;
    }

    /**
     * 销毁解析器持有的资源：丢弃已收集的请求体字节，以取消原因落定内容凭据，返回销毁完成凭据。
     * <p>幂等且线程安全，任意时刻可调：无在飞解码任务时就地清理；有在飞任务时委托该任务
     * 在锁内观察到销毁请求后收尾，凭据在收尾实际完成后落定。重复调用返回同一凭据。
     * 销毁后 offer 与 parse 不再收集或收尾。</p>
     *
     * @return 销毁完成凭据，不为 {@code null}；已收集字节丢弃且在途凭据落定后正常完成
     */
    @Override
    public CompletableFuture<Void> destroy() {
        lock.lock();
        try {
            if (destroyRequested) {
                return destroySignal;
            }
            destroyRequested = true;
            destroyCause = new CancellationException("json content parser destroyed");
            if (inputEnded && !finished) {
                // 有在飞解码任务（已提交或即将提交）：委托其在锁内观察到销毁请求后收尾并落定凭据
                return destroySignal;
            }
            chunks.clear();
            finished = true;
        } finally {
            lock.unlock();
        }
        result.completeExceptionally(destroyCause);
        destroySignal.complete(null);
        return destroySignal;
    }

    /**
     * 卸载未受理的收尾：解码任务不会运行，就地丢弃已收集字节并落定失败，
     * 取内容方不会等待一个不会运行的任务。未受理回调到达时输入必已收口且解码未运行，
     * 无在飞工作可委托，清理就地执行。
     */
    private void offloadRejected() {
        RequestParseException cause = new RequestParseException(
                "json body parsing task is not accepted", StatusLine.SERVICE_UNAVAILABLE);
        lock.lock();
        try {
            finished = true;
            chunks.clear();
        } finally {
            lock.unlock();
        }
        result.completeExceptionally(cause);
        destroySignal.complete(null);
    }

    /**
     * 解码任务：在卸载线程上把已收集分块一次精确拼接后解码校验。
     * <p>起始在锁内观察销毁请求，命中则不再解码，直接以取消原因收尾；
     * 解码在锁外执行，收尾时置终结标志并复查销毁请求，命中则内容以取消原因落定，
     * 杜绝「委托落空」的漏销毁。失败与销毁路径一并落定销毁完成凭据。</p>
     */
    private void decode() {
        List<byte[]> collected;
        long size;
        boolean destroyedAtStart;
        lock.lock();
        try {
            destroyedAtStart = destroyRequested;
            collected = destroyedAtStart ? null : List.copyOf(chunks);
            size = totalBytes;
            chunks.clear();
            if (destroyedAtStart) {
                finished = true;
            }
        } finally {
            lock.unlock();
        }
        if (destroyedAtStart) {
            result.completeExceptionally(destroyCause);
            destroySignal.complete(null);
            return;
        }
        Object content = null;
        Throwable failure = null;
        try {
            content = decodeAndValidate(collected, size);
        } catch (RuntimeException | Error ex) {
            failure = ex;
        }
        boolean destroyNow;
        lock.lock();
        try {
            finished = true;
            destroyNow = destroyRequested;
        } finally {
            lock.unlock();
        }
        if (destroyNow) {
            result.completeExceptionally(destroyCause);
            destroySignal.complete(null);
        } else if (failure != null) {
            result.completeExceptionally(failure);
            destroySignal.complete(null);
        } else {
            result.complete(content);
        }
    }

    /**
     * 拼接并校验 JSON 请求体：按收集总长一次分配拼接数组，免扩容中转；
     * 全体积按构造期判定的字符集一次解码，跨分块的多字节字符不被截断。
     *
     * @param collected 按到达顺序收集的分块字节
     * @param size      分块字节总数
     * @return trim 后的 JSON 字符串，空白请求体补 {@code {}}
     * @throws RequestParseException 当请求体不是花括号包裹的 JSON 对象时抛出
     */
    private Object decodeAndValidate(List<byte[]> collected, long size) {
        byte[] bytes = new byte[Math.toIntExact(size)];
        int offset = 0;
        for (byte[] chunk : collected) {
            System.arraycopy(chunk, 0, bytes, offset, chunk.length);
            offset += chunk.length;
        }
        String text = new String(bytes, charset);
        if (text.isBlank()) {
            return "{}";
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            throw new RequestParseException("The request body is not a valid json", StatusLine.BAD_REQUEST);
        }
        return trimmed;
    }
}