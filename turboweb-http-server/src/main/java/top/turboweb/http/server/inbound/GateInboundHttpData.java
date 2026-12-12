package top.turboweb.http.server.inbound;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.handler.codec.http.HttpRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 入站门产生的流式请求载体实现：请求头一次性持有，请求体经单订阅热流交付。
 * <p>
 * 请求体分块由入站门处理器在 eventLoop 线程 retain 后入队，所有权归本载体。
 * 交付采用借用语义：分块仅在订阅者 onNext 回调同步执行期间有效，回调返回后由本载体立即释放；
 * 订阅者如需跨回调或跨线程持有，须在 onNext 内自行 retain 并负责后续释放。
 * 取消、异常终止或连接失活时，仍在队列中（尚未交付）的分块由本载体统一释放。
 * 取消或异常终止时经终止信号通知入站门恢复读控；正常收齐由入站门自行感知，不发终止信号。
 * 已交付分块由本载体在 onNext 返回后释放，订阅者只释放自己 retain 的引用，二者不重叠。
 * 队列中已有多个就绪分块时，零拷贝合并为组合分块交付以减少回调次数，借用与 retain 契约对组合分块同样成立。
 * </p>
 * <p>
 * 已入队但尚未交付的字节数以原子计数承载，供入站门按水位裁决是否继续读取。
 * 本类为入站门的内部实现，生产侧方法仅供入站门处理器调用；下游仅经 {@link StreamInBoundHttpData} 契约访问。
 * </p>
 */
public final class GateInboundHttpData implements StreamInBoundHttpData {

    /** 单次合并交付的组件数上限，避免超大批次触发组合分块内部合并拷贝 */
    private static final int MAX_BATCH_COMPONENTS = 16;

    /** 请求头 */
    private final HttpRequest head;

    /** 分块交付后的读信号，触发入站门按水位恢复读取 */
    private final Runnable readSignal;

    /** 请求体提前终止（取消或异常）时的通知信号，触发入站门恢复读控；仅在终止状态实际迁移时触发一次 */
    private final Runnable terminationSignal;

    /** 队列、信汇、需求与终止状态的可重入互斥锁 */
    private final ReentrantLock lock = new ReentrantLock();

    /** 已入队尚未交付的分块，FIFO，所有权归本载体 */
    private final ArrayDeque<ByteBuf> queue = new ArrayDeque<>();

    /** 已入队但尚未交付的字节数 */
    private final AtomicLong queuedBytes = new AtomicLong();

    /** 订阅信汇，订阅时设置；仅单订阅 */
    private FluxSink<ByteBuf> sink;

    /** 订阅者累计需求 */
    private long demand;

    /** 请求体是否已收齐 */
    private boolean completed;

    /** 是否已终止（正常结束、取消或异常），终止后不再接受入队 */
    private boolean closed;

    /** 是否正在交付，串行化 drain 避免订阅者回调内再请求引发递归 */
    private boolean draining;

    /** 对外交付的请求体热流 */
    private final Flux<ByteBuf> body;

    /**
     * 建立流式载体。
     *
     * @param head              请求头，不能为空
     * @param readSignal        分块交付后的读信号，不能为空
     * @param terminationSignal 请求体提前终止（取消或异常）时的通知信号，不能为空
     */
    public GateInboundHttpData(HttpRequest head, Runnable readSignal, Runnable terminationSignal) {
        this.head = Objects.requireNonNull(head, "head must not be null");
        this.readSignal = Objects.requireNonNull(readSignal, "readSignal must not be null");
        this.terminationSignal = Objects.requireNonNull(terminationSignal, "terminationSignal must not be null");
        this.body = Flux.create(this::subscribe, FluxSink.OverflowStrategy.BUFFER);
    }

    @Override
    public HttpRequest request() {
        return head;
    }

    @Override
    public Flux<ByteBuf> receiveBody() {
        return body;
    }

    /**
     * 已入队但尚未交付的字节数，供入站门水位裁决。
     *
     * @return 未交付字节数
     */
    public long queuedBytes() {
        return queuedBytes.get();
    }

    /**
     * 入队一个请求体分块：分块已由入站门 retain，所有权移交本载体。
     * 已终止时入队被拒，分块就地释放。仅由 eventLoop 线程调用。
     *
     * @param buf 已 retain 的请求体分块
     */
    public void enqueue(ByteBuf buf) {
        lock.lock();
        try {
            if (closed) {
                buf.release();
                return;
            }
            queue.add(buf);
            queuedBytes.addAndGet(buf.readableBytes());
            drain();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 请求体收齐：队列交付完毕后流正常结束。仅由 eventLoop 线程调用。
     */
    public void complete() {
        lock.lock();
        try {
            completed = true;
            drain();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 异常终止请求体：释放尚未交付的分块，订阅者以异常收场，
     * 随后触发终止信号通知入站门恢复读控。入站门在 eventLoop 线程调用，编排收尾可在任务线程调用；
     * 本方法持锁并以终止状态守卫幂等，跨线程调用安全。
     *
     * @param cause 终止原因
     */
    public void abort(Throwable cause) {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            releaseQueued();
            if (sink != null) {
                sink.error(cause);
            }
            terminationSignal.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 请求体流是否已终止（正常结束、取消或异常终止）。
     *
     * @return 已终止返回 true
     */
    public boolean isTerminated() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 订阅回调：仅允许单订阅，订阅即交付已入队分块。
     */
    private void subscribe(FluxSink<ByteBuf> s) {
        lock.lock();
        try {
            if (sink != null || closed) {
                s.error(new IllegalStateException("request body stream allows a single subscription"));
                return;
            }
            sink = s;
            s.onRequest(n -> {
                lock.lock();
                try {
                    demand = (demand + n < 0) ? Long.MAX_VALUE : demand + n;
                    drain();
                } finally {
                    lock.unlock();
                }
            });
            s.onCancel(this::cancel);
            s.onDispose(this::cancel);
            drain();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 订阅者取消或流被丢弃：释放尚未交付的分块，
     * 随后触发终止信号通知入站门恢复读控。
     */
    private void cancel() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            releaseQueued();
            terminationSignal.run();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 按需求交付队列分块：出队、交付与交付后释放在锁内一体完成，一次交付消耗一份需求。
     * 就绪分块多于一个时合并为组合分块交付。
     * 分块仅在 onNext 期间有效，回调返回后释放本载体持有的引用，订阅者已 retain 的引用不受影响。
     * 仅在已有 drain 运行时直接返回，由外层循环承接新增需求与分块。调用方须持有 {@link #lock}。
     */
    private void drain() {
        if (draining) {
            return;
        }
        draining = true;
        try {
            if (sink == null || closed) {
                return;
            }
            while (!closed && demand > 0 && !queue.isEmpty()) {
                ByteBuf buf = takeBatch();
                demand--;
                try {
                    sink.next(buf);
                } finally {
                    // onNext 返回即释放本载体引用；订阅者如需持有须已在回调内 retain
                    buf.release();
                }
                readSignal.run();
            }
            if (!closed && completed && queue.isEmpty()) {
                closed = true;
                sink.complete();
            }
        } finally {
            draining = false;
        }
    }

    /**
     * 出队一个交付单元：就绪分块多于一个时零拷贝聚合为组合分块，
     * 组件数至多 {@link #MAX_BATCH_COMPONENTS}，余量留给后续交付；单块原样返回。
     * 组件所有权随之移交组合分块，释放组合分块即级联释放组件。调用方须持有 {@link #lock}。
     *
     * @return 本次交付单元，所有权归调用方
     */
    private ByteBuf takeBatch() {
        ByteBuf first = queue.remove();
        queuedBytes.addAndGet(-first.readableBytes());
        if (queue.isEmpty()) {
            return first;
        }
        CompositeByteBuf batch = first.alloc().compositeBuffer(MAX_BATCH_COMPONENTS);
        batch.addComponent(true, first);
        int components = 1;
        while (components < MAX_BATCH_COMPONENTS && !queue.isEmpty()) {
            ByteBuf next = queue.remove();
            queuedBytes.addAndGet(-next.readableBytes());
            batch.addComponent(true, next);
            components++;
        }
        return batch;
    }

    /**
     * 释放队列中尚未交付的分块。调用方须持有 {@link #lock}。
     */
    private void releaseQueued() {
        ByteBuf buf;
        while ((buf = queue.poll()) != null) {
            queuedBytes.addAndGet(-buf.readableBytes());
            buf.release();
        }
    }
}
