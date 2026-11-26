package top.turboweb.websocket;

import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.MicroTaskExecutor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SessionWorkScheduler} 与 {@link MicroTaskExecutor} 之间的协作协议：未受理收尾可能发生在
 * 提交线程或执行线程、受理阶段异常先以未受理收尾再向提交方抛出、受理阶段不得持有调度器锁，
 * 逐条核对帧引用归还与调度器复位。
 */
class SessionWorkSchedulerProtocolTest {

    @Test
    void rejectionOnWorkerThreadDropsPendingAndRecovers() throws Exception {
        ScriptedMicroTaskExecutor executor = new ScriptedMicroTaskExecutor();
        List<String> executed = new ArrayList<>();
        SessionWorkScheduler scheduler = new SessionWorkScheduler(executor,
                frame -> executed.add(((TextWebSocketFrame) frame).text()));
        TextWebSocketFrame inFlight = new TextWebSocketFrame("in-flight");
        TextWebSocketFrame queuedFirst = new TextWebSocketFrame("queued-first");
        TextWebSocketFrame queuedSecond = new TextWebSocketFrame("queued-second");
        scheduleAndRelease(scheduler, inFlight);
        scheduleAndRelease(scheduler, queuedFirst);
        scheduleAndRelease(scheduler, queuedSecond);
        assertEquals(1, executor.pendingTasks());

        Thread rejecting = executor.abandonFirstOnWorkerThread();
        rejecting.join(5000);

        assertFalse(rejecting.isAlive(), "未受理收尾不得阻塞在执行线程上");
        assertEquals(0, inFlight.refCnt(), "被放弃的在途帧归还引用");
        assertEquals(0, queuedFirst.refCnt(), "放弃时挂起帧一并丢弃并归还引用");
        assertEquals(0, queuedSecond.refCnt());
        assertTrue(executed.isEmpty());

        TextWebSocketFrame next = new TextWebSocketFrame("next");
        scheduleAndRelease(scheduler, next);
        assertEquals(1, executor.pendingTasks(), "放弃后调度器复位并可继续受理");
        executor.runNext();

        assertEquals(List.of("next"), executed);
        assertEquals(0, next.refCnt());
    }

    @Test
    void submitFailureDuringAdvanceReleasesFramesAndRecovers() {
        ScriptedMicroTaskExecutor executor = new ScriptedMicroTaskExecutor();
        List<String> executed = new ArrayList<>();
        SessionWorkScheduler scheduler = new SessionWorkScheduler(executor,
                frame -> executed.add(((TextWebSocketFrame) frame).text()));
        TextWebSocketFrame first = new TextWebSocketFrame("first");
        TextWebSocketFrame second = new TextWebSocketFrame("second");
        TextWebSocketFrame third = new TextWebSocketFrame("third");
        scheduleAndRelease(scheduler, first);
        scheduleAndRelease(scheduler, second);
        scheduleAndRelease(scheduler, third);

        executor.throwOnNextSubmit = true;
        IllegalStateException ex = assertThrows(IllegalStateException.class, executor::runNext);

        assertEquals("submit failed", ex.getMessage());
        assertEquals(List.of("first"), executed);
        assertEquals(0, first.refCnt());
        assertEquals(0, second.refCnt(), "受理失败的在途帧归还引用");
        assertEquals(0, third.refCnt(), "受理失败时挂起帧一并丢弃并归还引用");
        assertEquals(0, executor.pendingTasks());

        TextWebSocketFrame fourth = new TextWebSocketFrame("fourth");
        scheduleAndRelease(scheduler, fourth);
        assertEquals(1, executor.pendingTasks(), "受理失败后调度器复位并继续受理");
        executor.runNext();

        assertEquals(List.of("first", "fourth"), executed);
        assertEquals(0, fourth.refCnt());
    }

    @Test
    void firstSubmitFailurePropagatesToScheduleCaller() {
        ScriptedMicroTaskExecutor executor = new ScriptedMicroTaskExecutor();
        List<String> executed = new ArrayList<>();
        SessionWorkScheduler scheduler = new SessionWorkScheduler(executor,
                frame -> executed.add(((TextWebSocketFrame) frame).text()));
        executor.throwOnNextSubmit = true;
        TextWebSocketFrame first = new TextWebSocketFrame("first");

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> scheduler.schedule(first));

        assertEquals("submit failed", ex.getMessage());
        assertEquals(1, first.refCnt(), "受理失败只归还调度器自持的引用，提交方引用仍持有");
        first.release();
        assertEquals(0, first.refCnt());

        TextWebSocketFrame next = new TextWebSocketFrame("next");
        scheduleAndRelease(scheduler, next);
        assertEquals(1, executor.pendingTasks(), "受理失败后调度器复位并继续受理");
        executor.runNext();

        assertEquals(List.of("next"), executed);
        assertEquals(0, next.refCnt());
    }

    @Test
    void executorSubmitRunsWithoutHoldingSchedulerLock() throws Exception {
        ScriptedMicroTaskExecutor executor = new ScriptedMicroTaskExecutor();
        List<String> executed = new ArrayList<>();
        SessionWorkScheduler scheduler = new SessionWorkScheduler(executor,
                frame -> executed.add(((TextWebSocketFrame) frame).text()));
        AtomicReference<Throwable> concurrentFailure = new AtomicReference<>();
        CountDownLatch concurrentScheduleDone = new CountDownLatch(1);
        executor.onSubmit = () -> {
            Thread.ofVirtual().start(() -> {
                try {
                    TextWebSocketFrame concurrent = new TextWebSocketFrame("concurrent");
                    scheduler.schedule(concurrent);
                    concurrent.release();
                } catch (Throwable failure) {
                    concurrentFailure.set(failure);
                } finally {
                    concurrentScheduleDone.countDown();
                }
            });
            try {
                assertTrue(concurrentScheduleDone.await(3, TimeUnit.SECONDS),
                        "受理阶段不得持有调度器锁，否则并发提交会被阻塞");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
        TextWebSocketFrame first = new TextWebSocketFrame("first");

        scheduleAndRelease(scheduler, first);
        executor.onSubmit = null;

        assertNull(concurrentFailure.get());
        assertTrue(concurrentScheduleDone.await(3, TimeUnit.SECONDS));
        assertEquals(1, executor.pendingTasks(), "并发提交的帧排在在途帧之后");

        executor.runNext();
        executor.runNext();

        assertEquals(List.of("first", "concurrent"), executed);
        assertEquals(0, first.refCnt());
    }

    /**
     * 提交一帧并模拟入站处理器返回后释放自持引用。
     */
    private static void scheduleAndRelease(SessionWorkScheduler scheduler, TextWebSocketFrame frame) {
        scheduler.schedule(frame);
        frame.release();
    }

    /**
     * 可编排收尾时机的执行器替身：受理的提交按顺序暂存，由用例显式推进执行；
     * 可在受理阶段插入钩子、可令下一次提交先以未受理收尾再抛出异常、可模拟
     * 排队任务被放弃并在线程方以未受理收尾。
     */
    private static final class ScriptedMicroTaskExecutor implements MicroTaskExecutor {

        /**
         * 已受理、等待用例推进执行的任务
         */
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        /**
         * 与任务一一对应的收尾回调
         */
        private final ArrayDeque<FinallyHandler> finallyHandlers = new ArrayDeque<>();

        /**
         * 受理阶段同步执行的钩子，用于观察提交时调度器的持锁情况
         */
        Runnable onSubmit;

        /**
         * 置为 true 时下一次提交先以未受理收尾，再抛出受理异常
         */
        boolean throwOnNextSubmit;

        @Override
        public void submit(Runnable task, FinallyHandler finallyHandler) {
            if (throwOnNextSubmit) {
                throwOnNextSubmit = false;
                finallyHandler.onFinally(
                        new FinallySignal(FinallySignal.CallbackThread.SUBMITTER, FinallyType.NOT_ACCEPT));
                throw new IllegalStateException("submit failed");
            }
            Runnable hook = onSubmit;
            if (hook != null) {
                hook.run();
            }
            tasks.addLast(task);
            finallyHandlers.addLast(finallyHandler);
        }

        /**
         * 已受理但尚未执行的任务数
         */
        int pendingTasks() {
            return tasks.size();
        }

        /**
         * 放弃第一个已受理的任务，并在新建虚拟线程中以未受理回调其收尾，返回该线程。
         */
        Thread abandonFirstOnWorkerThread() {
            if (tasks.pollFirst() == null) {
                throw new IllegalStateException("no pending submission");
            }
            FinallyHandler finallyHandler = finallyHandlers.pollFirst();
            return Thread.ofVirtual().start(() -> finallyHandler.onFinally(
                    new FinallySignal(FinallySignal.CallbackThread.WORKER, FinallyType.NOT_ACCEPT)));
        }

        /**
         * 执行下一个已受理的任务，任务结束后以执行完毕状态发出收尾回调；任务异常原样抛出。
         */
        void runNext() {
            Runnable task = tasks.pollFirst();
            FinallyHandler finallyHandler = finallyHandlers.pollFirst();
            if (task == null) {
                throw new IllegalStateException("no pending task");
            }
            try {
                task.run();
            } finally {
                finallyHandler.onFinally(
                        new FinallySignal(FinallySignal.CallbackThread.WORKER, FinallyType.EXECUTED));
            }
        }
    }
}