package top.turboweb.concurrent.thread;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 平台线程微任务执行器：参数校验、提交收尾语义、未受理收尾、队列满后扩容与关闭等待。
 */
class PlatformThreadMicroTaskExecutorTest {

    /** 收集一次提交的收尾信号：既有收尾必达契约下，信号为 null 即收尾未发生。 */
    private static final class SignalCatcher implements MicroTaskExecutor.FinallyHandler {

        private volatile MicroTaskExecutor.FinallySignal signal;
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public void onFinally(MicroTaskExecutor.FinallySignal finallySignal) {
            calls.incrementAndGet();
            this.signal = finallySignal;
        }

        /** 收尾回调被调用的次数：收尾必达且仅一次契约下必须恒为 1。 */
        int calls() {
            return calls.get();
        }

        boolean executed() {
            MicroTaskExecutor.FinallySignal s = signal;
            return s != null && s.finallyType() == MicroTaskExecutor.FinallyType.EXECUTED;
        }

        boolean notAccepted() {
            MicroTaskExecutor.FinallySignal s = signal;
            return s != null && s.finallyType() == MicroTaskExecutor.FinallyType.NOT_ACCEPT;
        }
    }

    /** 以固定名称前缀走全参静态工厂创建测试执行器。 */
    private static PlatformThreadMicroTaskExecutor newExecutor(int coreThreadNum, int maxThreadNum, int queueCapacity) {
        return PlatformThreadMicroTaskExecutor.of("platform-micro-test", coreThreadNum, maxThreadNum, queueCapacity);
    }

    /** 读私有线程池，为默认配置派生值与线程数取值取证。 */
    private static ThreadPoolExecutor threadPool(PlatformThreadMicroTaskExecutor executor) {
        try {
            Field f = PlatformThreadMicroTaskExecutor.class.getDeclaredField("threadPoolExecutor");
            f.setAccessible(true);
            return (ThreadPoolExecutor) f.get(executor);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("读不到 threadPoolExecutor，本类的取值用例无法取证", e);
        }
    }

    @Test
    void nonPositiveArgumentsAreRejected() {
        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class,
                () -> newExecutor(0, 1, 1));
        assertEquals("coreThreadNum must be greater than 0", e1.getMessage());
        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                () -> newExecutor(2, 1, 1));
        assertEquals("maxThreadNum must not be less than coreThreadNum", e2.getMessage());
        IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class,
                () -> newExecutor(1, 1, 0));
        assertEquals("queueCapacity must be greater than 0", e3.getMessage());
    }

    @Test
    void nullThreadNameIsRejectedByFactories() {
        NullPointerException e1 = assertThrows(NullPointerException.class,
                () -> PlatformThreadMicroTaskExecutor.of(null));
        assertEquals("threadName must not be null", e1.getMessage());
        NullPointerException e2 = assertThrows(NullPointerException.class,
                () -> PlatformThreadMicroTaskExecutor.of(null, 1, 1, 1));
        assertEquals("threadName must not be null", e2.getMessage());
    }

    @Test
    void constructorIsNotPubliclyExposed() {
        for (Constructor<?> constructor : PlatformThreadMicroTaskExecutor.class.getDeclaredConstructors()) {
            assertFalse(Modifier.isPublic(constructor.getModifiers()),
                    "构造器不得对外暴露，实例创建须经静态工厂方法");
        }
    }

    @Test
    void defaultFactoryDerivesSizesFromCpuCount() {
        int cpuNum = Runtime.getRuntime().availableProcessors();
        int expectedCore = Math.max(8, cpuNum);
        try (PlatformThreadMicroTaskExecutor executor = PlatformThreadMicroTaskExecutor.of("default-factory-test")) {
            ThreadPoolExecutor tpe = threadPool(executor);
            assertEquals(expectedCore, tpe.getCorePoolSize(), "核心线程数默认为CPU核心数，最小为8");
            assertEquals(expectedCore * 2, tpe.getMaximumPoolSize(), "最大线程数默认为核心线程数的2倍");
            assertEquals(1024, tpe.getQueue().remainingCapacity(), "队列容量默认为1024");
            assertTrue(tpe.allowsCoreThreadTimeOut(), "核心线程允许超时回收");
        }
    }

    @Test
    void threadsAreNamedAfterGivenPrefix() throws Exception {
        try (PlatformThreadMicroTaskExecutor executor =
                     PlatformThreadMicroTaskExecutor.of("named-platform-test", 1, 2, 4)) {
            AtomicReference<String> workerName = new AtomicReference<>();
            CountDownLatch ran = new CountDownLatch(1);
            executor.submit(() -> {
                workerName.set(Thread.currentThread().getName());
                ran.countDown();
            }, new SignalCatcher());

            assertTrue(ran.await(5, TimeUnit.SECONDS), "任务必须被执行以取证工作线程名");
            assertTrue(workerName.get().startsWith("named-platform-test-"),
                    () -> "工作线程名须以指定名称为前缀，实际为 " + workerName.get());
        }
    }

    @Test
    void nullTaskOrHandlerThrowsNpeBeforeAnyQueueing() {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 2, 4);
        try {
            SignalCatcher catcher = new SignalCatcher();
            NullPointerException e1 = assertThrows(NullPointerException.class,
                    () -> executor.submit(null, catcher));
            assertEquals("task must not be null", e1.getMessage());
            NullPointerException e2 = assertThrows(NullPointerException.class,
                    () -> executor.submit(() -> { }, null));
            assertEquals("finallyHandler must not be null", e2.getMessage());
            assertFalse(catcher.notAccepted(), "参数校验先于任何资源动作，不得触发收尾回调");
        } finally {
            executor.close();
        }
    }

    @Test
    void submittedTaskRunsAndReportsExecutedOnWorkerThread() throws Exception {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 2, 4);
        CountDownLatch ran = new CountDownLatch(1);
        try {
            SignalCatcher catcher = new SignalCatcher();
            executor.submit(ran::countDown, catcher);
            assertTrue(ran.await(5, TimeUnit.SECONDS), "任务必须在 5s 内被执行");
            // 收尾回调在任务执行完之后才触发，与倒计数之间无先后保证，须轮询等待
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!catcher.executed() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(catcher.executed(), "受理的任务执行完毕必须以已执行收尾");
            assertEquals(MicroTaskExecutor.FinallySignal.CallbackThread.WORKER,
                    catcher.signal.callbackThread(), "执行收尾必须发生在承载任务的工作线程方");
        } finally {
            executor.close();
        }
    }

    @Test
    void submitAfterCloseIsNotAcceptedWithoutThrowing() {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 2, 4);
        executor.close();
        AtomicInteger ran = new AtomicInteger();
        SignalCatcher catcher = new SignalCatcher();
        executor.submit(ran::incrementAndGet, catcher);
        assertTrue(catcher.notAccepted(), "关闭后提交必须以未受理收尾");
        assertEquals(MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER,
                catcher.signal.callbackThread(), "未受理收尾必须发生在提交线程方");
        assertEquals(0, ran.get(), "未受理的任务不得执行");
    }

    @Test
    @DisplayName("try-with-resources 走 close()，已受理任务跑完且重复关闭幂等")
    void closeWaitsForAcceptedTasksAndIsIdempotent() {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 2, 4);
        AtomicInteger executed = new AtomicInteger();
        SignalCatcher catcher = new SignalCatcher();
        try (executor) {
            executor.submit(executed::incrementAndGet, catcher);
        }
        // close 等待执行器终止：返回时已受理任务已执行完毕并收尾
        assertEquals(1, executed.get(), "close 返回时已受理的任务必须执行完毕");
        assertTrue(catcher.executed(), "已受理的任务在关闭后仍要以已执行收尾");
        executor.close();
        assertEquals(1, executed.get(), "重复 close() 必须幂等，不得重复执行或丢任务");
    }

    @Test
    @DisplayName("线程数与队列皆满时以未受理收尾，不抛异常")
    void submitRejectedWhenThreadsAndQueueAreFull() throws Exception {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 1, 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                started.countDown();
                await(gate);
            }, new SignalCatcher());
            assertTrue(started.await(5, TimeUnit.SECONDS), "阻塞任务必须已占住唯一线程");
            executor.submit(() -> { }, new SignalCatcher());
            AtomicInteger ran = new AtomicInteger();
            SignalCatcher rejected = new SignalCatcher();
            executor.submit(ran::incrementAndGet, rejected);

            assertTrue(rejected.notAccepted(), "线程数与队列皆满时必须以未受理收尾");
            assertEquals(MicroTaskExecutor.FinallySignal.CallbackThread.SUBMITTER,
                    rejected.signal.callbackThread(), "未受理收尾必须发生在提交线程方");
            assertEquals(0, ran.get(), "未受理的任务不得执行");
        } finally {
            gate.countDown();
            executor.close();
        }
    }

    @Test
    @DisplayName("队列满后扩容到最大线程数，队列未满时并发恒为核心线程数")
    void maximumThreadNumTakesEffectOnlyWhenQueueIsFull() throws Exception {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 2, 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch overflowRan = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                started.countDown();
                await(gate);
            }, new SignalCatcher());
            assertTrue(started.await(5, TimeUnit.SECONDS), "阻塞任务必须已占住核心线程");
            // 第二个任务进入队列：核心线程数已达，队列未满时不扩容
            executor.submit(() -> await(gate), new SignalCatcher());
            assertEquals(1, threadPool(executor).getPoolSize(), "队列未满时不得扩容");
            // 第三个任务遇队列满：扩容到最大线程数并立即执行
            SignalCatcher overflow = new SignalCatcher();
            executor.submit(overflowRan::countDown, overflow);
            assertTrue(overflowRan.await(5, TimeUnit.SECONDS), "队列满后必须扩容执行");
            assertEquals(2, threadPool(executor).getPoolSize(), "扩容后的线程数不得超过最大线程数");
            assertEquals(MicroTaskExecutor.FinallySignal.CallbackThread.WORKER,
                    overflow.signal.callbackThread(), "扩容线程执行的收尾发生在工作线程方");
        } finally {
            gate.countDown();
            executor.close();
        }
    }

    @Test
    @DisplayName("收尾回调自身抛异常：工作线程不死亡重建，后续任务仍在同一承载线程执行")
    void callbackFailureDoesNotKillWorkerThread() throws Exception {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 2, 4);
        try {
            AtomicReference<String> firstWorker = new AtomicReference<>();
            AtomicReference<String> secondWorker = new AtomicReference<>();
            CountDownLatch firstDone = new CountDownLatch(1);
            CountDownLatch secondDone = new CountDownLatch(1);
            AtomicInteger callbackCalls = new AtomicInteger();

            executor.submit(() -> {
                firstWorker.set(Thread.currentThread().getName());
                firstDone.countDown();
            }, signal -> {
                callbackCalls.incrementAndGet();
                throw new IllegalStateException("callback boom");
            });
            assertTrue(firstDone.await(5, TimeUnit.SECONDS), "第一个任务应被执行");

            executor.submit(() -> {
                secondWorker.set(Thread.currentThread().getName());
                secondDone.countDown();
            }, new SignalCatcher());
            assertTrue(secondDone.await(5, TimeUnit.SECONDS), "回调抛异常后的后续任务仍应被执行");

            assertEquals(1, callbackCalls.get(), "收尾回调必须恰好一次");
            assertEquals(firstWorker.get(), secondWorker.get(),
                    "回调异常不得杀死承载工作线程：后续任务应在同一工作线程执行");
        } finally {
            executor.close();
        }
    }

    @Test
    @DisplayName("未受理收尾回调抛异常不向提交方传播")
    void notAcceptCallbackFailureDoesNotPropagate() throws Exception {
        PlatformThreadMicroTaskExecutor executor = newExecutor(1, 1, 1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                started.countDown();
                await(gate);
            }, new SignalCatcher());
            assertTrue(started.await(5, TimeUnit.SECONDS), "阻塞任务必须已占住唯一线程");
            executor.submit(() -> { }, new SignalCatcher());
            assertDoesNotThrow(() -> executor.submit(() -> { }, signal -> {
                throw new IllegalStateException("callback boom");
            }), "未受理收尾回调的异常必须就地记账，不向提交方传播");
        } finally {
            gate.countDown();
            executor.close();
        }
    }

    /** 等闸门放行；测试线程被中断时恢复中断状态后返回，避免用例挂死在等待上。 */
    private static void await(CountDownLatch gate) {
        try {
            gate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}