package top.turboweb.websocket;

import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.concurrent.thread.MicroTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 会话级工作调度器：同一会话提交的帧按提交顺序逐个交给微任务执行器执行，
 * 同一时刻至多一个帧在途；不同会话的调度器互不阻塞。
 * <p>
 * 帧在提交前自持一次引用：执行完毕由任务体归还，未受理（执行器拒绝、排队被放弃）
 * 由收尾回调归还，提交方仍须按自身语义释放它持有的引用。待执行队列有界，
 * 队列已满时新到帧不排队，直接归还引用并记录告警，即过载保护。
 * </p>
 * <p>
 * 关闭后不再受理新帧：提交的帧直接归还引用并记录告警，挂起的待执行帧一并归还引用；
 * 已交给执行器的在途帧不受影响，仍按执行器语义执行完毕。关闭只丢弃尚未开始的帧，
 * 不与在途帧做顺序编排。本类不创建线程，帧推进全部经由构造时注入的执行器。
 * </p>
 */
public final class SessionWorkScheduler {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(SessionWorkScheduler.class);

    /**
     * 未指定有效容量时待执行队列的容量
     */
    private static final int DEFAULT_PENDING_CAPACITY = 32;

    /**
     * 帧推进所用的微任务执行器
     */
    private final MicroTaskExecutor executor;

    /**
     * 在途帧的执行体：由会话侧注入，决定一帧交给谁处理
     */
    private final Consumer<WebSocketFrame> frameConsumer;

    /**
     * 待执行帧，队首为下一个执行对象
     */
    private final BlockingQueue<WebSocketFrame> pending;

    /**
     * 保护 pending 与 running 的锁
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * 是否已有帧在途（已提交未执行或正在执行），与 pending 同受锁保护；
     * 为 false 时 pending 必为空
     */
    private boolean running;

    /**
     * 是否已关闭，与 pending、running 同受锁保护；为 true 时不再受理新帧
     */
    private boolean closed;

    /**
     * 以待执行队列的默认容量创建调度器。
     *
     * @param executor      帧推进所用的微任务执行器
     * @param frameConsumer 在途帧的执行体
     * @throws NullPointerException executor 或 frameConsumer 为 null
     */
    public SessionWorkScheduler(MicroTaskExecutor executor, Consumer<WebSocketFrame> frameConsumer) {
        this(executor, DEFAULT_PENDING_CAPACITY, frameConsumer);
    }

    /**
     * @param executor      帧推进所用的微任务执行器
     * @param cacheSize     待执行队列的容量，小于等于 0 时取默认容量
     * @param frameConsumer 在途帧的执行体
     * @throws NullPointerException executor 或 frameConsumer 为 null
     */
    public SessionWorkScheduler(MicroTaskExecutor executor, int cacheSize, Consumer<WebSocketFrame> frameConsumer) {
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.frameConsumer = Objects.requireNonNull(frameConsumer, "frameConsumer must not be null");
        int capacity = cacheSize > 0 ? cacheSize : DEFAULT_PENDING_CAPACITY;
        this.pending = new ArrayBlockingQueue<>(capacity);
    }

    /**
     * 提交一帧：按提交顺序执行，同一时刻至多一个帧在途，其余帧进入待执行队列。
     * <p>
     * 入队前自持一次引用。调度器已关闭或队列已满时该帧不排队也不执行，归还引用并记录告警，
     * 提交线程不阻塞。执行器拒绝受理时，未执行的在途帧与全部积压帧一并归还引用，
     * 调度器复位后可继续受理。
     * </p>
     *
     * @param frame 入站帧，不能为 null
     */
    public void schedule(WebSocketFrame frame) {
        Objects.requireNonNull(frame, "frame must not be null");
        // 调用方在本方法返回后释放其持有的引用，此处自持一次，供异步执行与丢弃两条路径归还
        frame.retain();
        boolean start = false;
        boolean overflow = false;
        boolean closedNow = false;
        lock.lock();
        try {
            if (closed) {
                closedNow = true;
            } else if (running) {
                overflow = !pending.offer(frame);
            } else {
                running = true;
                start = true;
            }
        } finally {
            lock.unlock();
        }
        if (closedNow) {
            dropInbound("websocket session scheduler is closed", frame);
            return;
        }
        if (overflow) {
            dropInbound("websocket session pending queue is full", frame);
            return;
        }
        if (start) {
            submit(frame);
        }
    }

    /**
     * 关闭调度器：此后提交的帧不再受理，直接归还引用并记录告警；挂起的待执行帧一并归还引用。
     * <p>
     * 已交给执行器的在途帧不受关闭影响，仍按执行器语义执行完毕或归还；本方法不等待也不打断
     * 在途帧。重复调用无副作用。
     * </p>
     */
    public void close() {
        List<WebSocketFrame> dropped;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            dropped = new ArrayList<>(pending);
            pending.clear();
        } finally {
            lock.unlock();
        }
        dropPending("websocket session scheduler is closed", dropped);
    }

    /**
     * 提交在途帧给执行器；执行器拒绝受理时归还在途帧并清空积压。
     *
     * @param frame 在途帧
     */
    private void submit(WebSocketFrame frame) {
        executor.submit(() -> runAndContinue(frame), signal -> {
            if (signal.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT) {
                release(frame);
                rejectPending();
            }
        });
    }

    /**
     * 执行在途帧并推进队列；帧归还与后续推进各自兜底，任一环节失败都不中断推进。
     *
     * @param frame 在途帧
     */
    private void runAndContinue(WebSocketFrame frame) {
        try {
            frameConsumer.accept(frame);
        } finally {
            release(frame);
            advance();
        }
    }

    /**
     * 推进队列：有积压帧则提交下一个，否则复位在途标志。
     * <p>
     * 取队首与复位在途标志同受锁保护，保证复位后提交的帧不会与正在推进的帧并发执行。
     * </p>
     */
    private void advance() {
        WebSocketFrame next;
        lock.lock();
        try {
            next = pending.poll();
            if (next == null) {
                running = false;
                return;
            }
        } finally {
            lock.unlock();
        }
        submit(next);
    }

    /**
     * 执行器拒绝受理：复位在途标志，清空并归还全部积压帧。
     */
    private void rejectPending() {
        List<WebSocketFrame> rejected;
        lock.lock();
        try {
            running = false;
            rejected = new ArrayList<>(pending);
            pending.clear();
        } finally {
            lock.unlock();
        }
        dropPending("websocket micro task executor rejected work", rejected);
    }

    /**
     * 丢弃一帧不受理的入站帧并记录告警。
     *
     * @param reason 不受理的原因，作为告警前缀
     * @param frame  不受理的帧
     */
    private void dropInbound(String reason, WebSocketFrame frame) {
        log.warn("{}, drop inbound frame of type {}", reason, frame.getClass().getSimpleName());
        release(frame);
    }

    /**
     * 丢弃一批挂起帧：先记录丢弃数量，再逐帧归还引用。
     *
     * @param reason 丢弃的原因，作为告警前缀
     * @param frames 待丢弃的帧
     */
    private void dropPending(String reason, List<WebSocketFrame> frames) {
        if (!frames.isEmpty()) {
            log.warn("{}, drop {} pending frames", reason, frames.size());
        }
        for (WebSocketFrame frame : frames) {
            release(frame);
        }
    }

    /**
     * 归还一帧的引用；归还失败只记录，不影响其余帧的归还。
     *
     * @param frame 待归还的帧
     */
    private void release(WebSocketFrame frame) {
        try {
            frame.release();
        } catch (Throwable releaseFailure) {
            log.warn("failed to release websocket frame", releaseFailure);
        }
    }
}