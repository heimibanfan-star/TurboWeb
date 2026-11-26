package top.turboweb.websocket;

import top.turboweb.concurrent.thread.MicroTaskExecutor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 会话级串行队列：同一会话的任务按提交顺序逐个交给微任务执行器执行，
 * 同一时刻至多一个任务在途；不同会话的队列互不阻塞。
 * <p>
 * 队列无界，入队即受理，不设积压上限；任务在真正执行前一直持有其携带的资源引用，
 * 由提交方在任务体或拒绝回调中归还。下游执行器拒绝受理时，在途任务与全部积压任务
 * 一并走拒绝回调，队列复位后可继续受理。
 * </p>
 * <p>
 * 队列状态由所属会话的 channel 持有，channel 关闭后随附件回收；实现不创建线程，
 * 任务推进全部经由构造时注入的执行器。
 * </p>
 */
final class SerialQueue {

    /**
     * 任务推进所用的微任务执行器
     */
    private final MicroTaskExecutor executor;

    /**
     * 待执行任务，队首为下一个执行对象
     */
    private final ArrayDeque<Task> pending = new ArrayDeque<>();

    /**
     * 保护 pending、running 与 closed 的锁
     */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * 是否已有任务在途（已提交未执行或正在执行），与 pending 同受锁保护
     */
    private boolean running;

    /**
     * 是否已关闭：关闭后拒绝新提交，已排队任务继续执行
     */
    private boolean closed;

    SerialQueue(MicroTaskExecutor executor) {
        this.executor = executor;
    }

    /**
     * 提交任务：按提交顺序执行；队列已关闭时任务不执行，改调其拒绝回调。
     *
     * @param body       任务体
     * @param onRejected 任务未执行时的拒绝回调，必须轻量且不得阻塞
     */
    void execute(Runnable body, Runnable onRejected) {
        boolean start = false;
        boolean rejected = false;
        lock.lock();
        try {
            if (closed) {
                rejected = true;
            } else {
                pending.addLast(new Task(body, onRejected));
                if (!running) {
                    running = true;
                    start = true;
                }
            }
        } finally {
            lock.unlock();
        }
        if (rejected) {
            onRejected.run();
            return;
        }
        if (start) {
            submitNext();
        }
    }

    /**
     * 关闭队列：不再受理新任务，已排队的任务按顺序执行完。
     */
    void close() {
        lock.lock();
        try {
            closed = true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取出队首任务提交给执行器；队列为空时复位在途标志。
     * <p>
     * 由提交侧在获取到执行时机后调用：同一时刻至多一个来源持有推进权，
     * 资源充足时执行器可能同步执行任务，调用方无须额外同步。
     * </p>
     */
    private void submitNext() {
        Task task;
        lock.lock();
        try {
            task = pending.pollFirst();
            if (task == null) {
                running = false;
                return;
            }
        } finally {
            lock.unlock();
        }
        executor.submit(() -> runAndContinue(task), signal -> {
            if (signal.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT) {
                task.onRejected().run();
                rejectPending();
            }
        });
    }

    /**
     * 执行任务并在结束后推进队列；任务抛出的异常不拦截，继续向上传播。
     *
     * @param task 待执行任务
     */
    private void runAndContinue(Task task) {
        try {
            task.body().run();
        } finally {
            advance();
        }
    }

    /**
     * 推进队列：有积压任务则提交下一个，否则复位在途标志。
     */
    private void advance() {
        boolean next;
        lock.lock();
        try {
            next = !pending.isEmpty();
            if (!next) {
                running = false;
            }
        } finally {
            lock.unlock();
        }
        if (next) {
            submitNext();
        }
    }

    /**
     * 执行器拒绝受理：清空积压任务并在锁外逐一拒绝，队列复位为可继续受理。
     */
    private void rejectPending() {
        List<Task> rejected;
        lock.lock();
        try {
            running = false;
            rejected = new ArrayList<>(pending);
            pending.clear();
        } finally {
            lock.unlock();
        }
        for (Task task : rejected) {
            task.onRejected().run();
        }
    }

    /**
     * 队列中的任务及其未执行时的拒绝回调。
     *
     * @param body       任务体
     * @param onRejected 任务未执行时的拒绝回调
     */
    private record Task(Runnable body, Runnable onRejected) {
    }
}