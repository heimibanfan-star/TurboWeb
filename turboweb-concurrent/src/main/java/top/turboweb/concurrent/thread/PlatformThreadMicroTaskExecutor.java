package top.turboweb.concurrent.thread;

import org.jspecify.annotations.NonNull;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 平台线程微任务执行器，实现 {@link MicroTaskExecutor}：以固定上限的平台线程承载虚拟线程
 * 无法卸载的阻塞型任务，以及需要脱离事件循环执行的续跑任务。
 * <p>
 * 以 {@link ThreadPoolExecutor} 装配，核心线程数、最大线程数与队列容量由使用方给定：
 * 线程数未达核心线程数时直接新建线程，达到后任务进入队列，队列打满后扩容至最大线程数，
 * 线程数与队列皆满时拒绝受理。因此队列未满时并发执行量恒为核心线程数，最大线程数只在
 * 队列打满后作为兜底参与；核心线程允许超时回收，空闲时线程数可回落至零。
 * <p>
 * 收尾语义：任务受理后执行完毕（正常返回或抛出异常）在承载执行的工作线程方以
 * {@link MicroTaskExecutor.FinallyType#EXECUTED} 收尾；执行器已关闭、线程数与队列皆满时
 * 在提交线程方以 {@link MicroTaskExecutor.FinallyType#NOT_ACCEPT} 收尾，不抛异常；
 * 受理阶段抛出的非拒绝异常先以未受理收尾，原异常继续向提交方传播。
 * <p>
 * 关闭语义：close 后不再受理新提交，已受理任务继续执行完毕；close 等待执行器终止后返回，
 * 正常返回时全部已受理任务都已完成收尾。重复调用为幂等操作。
 * <p>
 * 本类以<b>实例</b>为使用单位：线程池归属各实例，不共享全局任务状态，经静态工厂方法
 * {@link #of(String)} 或 {@link #of(String, int, int, int)} 创建即完成初始化，
 * 线程名前缀必传，容量参数由调用方指定或按默认配置派生。
 *
 * <pre>{@code
 * MicroTaskExecutor executor = PlatformThreadMicroTaskExecutor.of(
 *         "task-offload",  // 线程名称前缀
 *         8,      // 核心线程数
 *         16,     // 最大线程数
 *         1024    // 队列容量
 * );
 * executor.submit(() -> doBlockingWork(), signal -> { });
 * executor.close();
 * }</pre>
 */
public class PlatformThreadMicroTaskExecutor implements MicroTaskExecutor {

    /** 默认队列容量 */
    private static final int DEFAULT_QUEUE_CAPACITY = 1024;

    /** 默认核心线程数下限 */
    private static final int MIN_CORE_THREAD_NUM = 8;

    /** 空闲线程存活时间（分钟），核心线程与超额线程共用 */
    private static final long KEEP_ALIVE_MINUTES = 5L;

    /**
     * 命名平台线程工厂：线程名以给定前缀加自增编号，线程为守护线程，
     * 使用方未调用 close 时进程仍能正常退出。
     */
    private static final class PlatformThreadFactory implements ThreadFactory {

        private final AtomicLong threadId = new AtomicLong(0);
        private final String threadNamePrefix;

        private PlatformThreadFactory(String threadNamePrefix) {
            this.threadNamePrefix = threadNamePrefix;
        }

        @Override
        public Thread newThread(@NonNull Runnable r) {
            threadId.compareAndSet(Long.MAX_VALUE, 0);
            Thread thread = new Thread(r, threadNamePrefix + "-" + threadId.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        }
    }

    /** 平台线程池：核心线程数、最大线程数与队列容量按消费方给定值装配 */
    private final ThreadPoolExecutor threadPoolExecutor;

    /**
     * 构造平台线程微任务执行器，由静态工厂方法调用。
     * <p>
     * 内部固定：存活时间5分钟、核心队列为 {@link ArrayBlockingQueue}、拒绝策略
     * {@link ThreadPoolExecutor.AbortPolicy}、核心线程允许超时回收；工作线程以
     * {@code threadName} 为名称前缀且为守护线程。
     *
     * @param threadName    线程名称前缀，不能为null
     * @param coreThreadNum 核心线程数，必须大于0
     * @param maxThreadNum  最大线程数，不能小于核心线程数
     * @param queueCapacity 队列容量，必须大于0
     * @throws NullPointerException     threadName 为null
     * @throws IllegalArgumentException 核心线程数或队列容量不大于0，或最大线程数小于核心线程数
     */
    private PlatformThreadMicroTaskExecutor(String threadName, int coreThreadNum, int maxThreadNum, int queueCapacity) {
        Objects.requireNonNull(threadName, "threadName must not be null");
        if (coreThreadNum <= 0) {
            throw new IllegalArgumentException("coreThreadNum must be greater than 0");
        }
        if (maxThreadNum < coreThreadNum) {
            throw new IllegalArgumentException("maxThreadNum must not be less than coreThreadNum");
        }
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("queueCapacity must be greater than 0");
        }
        this.threadPoolExecutor = new ThreadPoolExecutor(
                coreThreadNum,
                maxThreadNum,
                KEEP_ALIVE_MINUTES,
                TimeUnit.MINUTES,
                new ArrayBlockingQueue<>(queueCapacity),
                new PlatformThreadFactory(threadName),
                new ThreadPoolExecutor.AbortPolicy()
        );
        // 核心线程同样允许超时回收，空闲时线程数可回落到0
        this.threadPoolExecutor.allowCoreThreadTimeOut(true);
    }

    /**
     * 创建平台线程微任务执行器，容量与线程数按默认配置派生：
     * 核心线程数为CPU核心数且最小为8，最大线程数为核心线程数的2倍，队列容量为1024。
     *
     * @param threadName 线程名称前缀，不能为null
     * @return 新的平台线程微任务执行器
     * @throws NullPointerException threadName 为null
     */
    public static PlatformThreadMicroTaskExecutor of(String threadName) {
        int cpuNum = Runtime.getRuntime().availableProcessors();
        int coreThreadNum = Math.max(MIN_CORE_THREAD_NUM, cpuNum);
        return of(threadName, coreThreadNum, coreThreadNum * 2, DEFAULT_QUEUE_CAPACITY);
    }

    /**
     * 创建平台线程微任务执行器，线程名前缀与容量参数按给定值。
     *
     * @param threadName    线程名称前缀，不能为null
     * @param coreThreadNum 核心线程数，必须大于0
     * @param maxThreadNum  最大线程数，不能小于核心线程数
     * @param queueCapacity 队列容量，必须大于0
     * @return 新的平台线程微任务执行器
     * @throws NullPointerException     threadName 为null
     * @throws IllegalArgumentException 核心线程数或队列容量不大于0，或最大线程数小于核心线程数
     */
    public static PlatformThreadMicroTaskExecutor of(String threadName, int coreThreadNum, int maxThreadNum,
                                                     int queueCapacity) {
        return new PlatformThreadMicroTaskExecutor(threadName, coreThreadNum, maxThreadNum, queueCapacity);
    }

    /**
     * 提交任务执行，不返回承载线程。
     * <p>
     * 线程数与队列皆满、或执行器已关闭时，在提交线程方以
     * {@link MicroTaskExecutor.FinallyType#NOT_ACCEPT} 收尾，不抛异常；
     * 受理阶段抛出的非拒绝异常先以未受理收尾，原异常继续向提交方传播。
     *
     * @param task           获取到工作线程后执行的任务，不能为null
     * @param finallyHandler 任务提交的收尾回调，不能为null
     * @throws NullPointerException task 或 finallyHandler 为null
     */
    @Override
    public void submit(Runnable task, FinallyHandler finallyHandler) {
        Objects.requireNonNull(task, "task must not be null");
        Objects.requireNonNull(finallyHandler, "finallyHandler must not be null");
        try {
            threadPoolExecutor.execute(withExecuteFinally(task, finallyHandler));
        } catch (RejectedExecutionException e) {
            // 线程数与队列皆满、或执行器已关闭：任务未开始执行，以未受理收尾
            notAccepted(finallyHandler);
        } catch (Throwable e) {
            // 受理阶段的非拒绝异常：先以未受理收尾，原异常继续向提交方传播
            notAccepted(finallyHandler);
            throw e;
        }
    }

    /**
     * 包装任务：任务执行完毕（正常返回或抛出异常）后，在承载执行的工作线程方以
     * {@link MicroTaskExecutor.FinallyType#EXECUTED} 收尾。
     *
     * @param task           待执行的任务
     * @param finallyHandler 收尾回调
     * @return 带执行完毕收尾通知的任务
     */
    private static Runnable withExecuteFinally(Runnable task, FinallyHandler finallyHandler) {
        return () -> {
            try {
                task.run();
            } finally {
                FinallyCallbackGuard.run(finallyHandler, new MicroTaskExecutor.FinallySignal(
                        MicroTaskExecutor.FinallySignal.CallbackThread.WORKER,
                        MicroTaskExecutor.FinallyType.EXECUTED));
            }
        };
    }

    /**
     * 以未受理收尾：任务未被受理，在提交线程方回调。
     * 回调自身抛出的异常由统一出口就地记账，不向提交方追加异常。
     *
     * @param finallyHandler 收尾回调
     */
    private static void notAccepted(FinallyHandler finallyHandler) {
        FinallyCallbackGuard.run(finallyHandler, new MicroTaskExecutor.FinallySignal(
                MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER,
                MicroTaskExecutor.FinallyType.NOT_ACCEPT));
    }

    /**
     * 关闭执行器：不再受理新提交，已受理任务继续执行完毕。
     * <p>
     * 先停止受理，再等待执行器终止；正常返回时全部已受理任务都已执行完毕并以已执行收尾。
     * 等待被中断时保留中断状态提前返回，剩余任务仍在后台继续执行。
     * 重复调用为幂等操作。
     */
    @Override
    public void close() {
        threadPoolExecutor.shutdown();
        try {
            threadPoolExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}