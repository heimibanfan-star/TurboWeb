package top.turboweb.websocket;

import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.VirtualThreadMicroTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SerialQueue} 的顺序、独立性与拒绝语义：以手动推进的执行器替身控制任务执行时机。
 */
class SerialQueueTest {

    private final ManualMicroTaskExecutor executor = new ManualMicroTaskExecutor();

    private final SerialQueue queue = new SerialQueue(executor);

    private final List<String> events = new ArrayList<>();

    @Test
    void tasksRunInSubmissionOrderOneAtATime() {
        queue.execute(() -> events.add("first"), () -> events.add("first-rejected"));
        queue.execute(() -> events.add("second"), () -> events.add("second-rejected"));

        assertEquals(1, executor.pendingTasks(), "同一队列同一时刻只允许一个任务在途");
        assertTrue(events.isEmpty(), "任务在推进前不得执行");

        executor.runNext();
        assertEquals(List.of("first"), events);
        assertEquals(1, executor.pendingTasks(), "前一个任务结束后才提交下一个");

        executor.runNext();
        assertEquals(List.of("first", "second"), events);
        assertEquals(0, executor.pendingTasks());
    }

    @Test
    void separateQueuesRunIndependently() {
        SerialQueue other = new SerialQueue(executor);

        queue.execute(() -> events.add("first"), () -> events.add("first-rejected"));
        other.execute(() -> events.add("second"), () -> events.add("second-rejected"));

        assertEquals(2, executor.pendingTasks(), "不同队列各自独立提交，互不等待");
        executor.runNext();
        executor.runNext();
        assertEquals(List.of("first", "second"), events);
    }

    @Test
    void failingTaskDoesNotStopQueue() {
        queue.execute(() -> {
            throw new IllegalStateException("boom");
        }, () -> events.add("first-rejected"));
        queue.execute(() -> events.add("second"), () -> events.add("second-rejected"));

        assertThrows(IllegalStateException.class, executor::runNext);
        executor.runNext();

        assertEquals(List.of("second"), events, "前一个任务抛异常不阻断后续任务");
        assertEquals(0, executor.pendingTasks());
    }

    @Test
    void rejectedSubmissionRejectsInFlightAndPendingTasks() {
        queue.execute(() -> events.add("first"), () -> events.add("first-rejected"));
        queue.execute(() -> events.add("second"), () -> events.add("second-rejected"));
        queue.execute(() -> events.add("third"), () -> events.add("third-rejected"));

        executor.accept = false;
        executor.runNext();

        assertEquals(List.of("first", "second-rejected", "third-rejected"), events,
                "执行器拒绝受理时，未执行的任务全部走拒绝回调");
        assertEquals(0, executor.pendingTasks());
    }

    @Test
    void inFlightFlagStaysSetWhileAdvancing() {
        queue.execute(() -> queue.execute(() -> events.add("second"), () -> events.add("second-rejected")),
                () -> events.add("first-rejected"));

        executor.runNext();
        assertEquals(1, executor.pendingTasks());

        queue.execute(() -> events.add("third"), () -> events.add("third-rejected"));

        assertEquals(1, executor.pendingTasks(), "推进期间在途标志必须保持，新任务不得并发提交");
    }

    @Test
    void queueResetsAfterRejection() {
        queue.execute(() -> events.add("first"), () -> events.add("first-rejected"));
        queue.execute(() -> events.add("second"), () -> events.add("second-rejected"));
        queue.execute(() -> events.add("third"), () -> events.add("third-rejected"));

        executor.accept = false;
        executor.runNext();

        executor.accept = true;
        queue.execute(() -> events.add("fourth"), () -> events.add("fourth-rejected"));

        assertEquals(1, executor.pendingTasks(), "拒绝后队列复位，可以继续受理新任务");
        executor.runNext();
        assertEquals(List.of("first", "second-rejected", "third-rejected", "fourth"), events,
                "已拒绝的任务不得残留在队列中重复执行");
    }

    @Test
    void closedQueueRejectsNewTasks() {
        queue.close();

        queue.execute(() -> events.add("executed"), () -> events.add("rejected"));

        assertEquals(List.of("rejected"), events);
        assertEquals(0, executor.pendingTasks());
    }

    @Test
    void closeLetsQueuedTasksFinish() {
        queue.execute(() -> events.add("first"), () -> events.add("first-rejected"));
        queue.execute(() -> events.add("second"), () -> events.add("second-rejected"));

        queue.close();
        executor.runNext();
        executor.runNext();

        assertEquals(List.of("first", "second"), events, "已排队任务继续按顺序执行完");
    }

    @Test
    void concurrentSubmittersAreNotBlockedByLock() throws Exception {
        VirtualThreadMicroTaskExecutor realExecutor =
                VirtualThreadMicroTaskExecutor.ofUnlimited("serial-queue-concurrent-test");
        SerialQueue concurrentQueue = new SerialQueue(realExecutor);
        int submitterCount = 4;
        CyclicBarrier barrier = new CyclicBarrier(submitterCount);
        CountDownLatch submitted = new CountDownLatch(submitterCount);
        CountDownLatch executed = new CountDownLatch(submitterCount);

        ExecutorService submitters = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory());
        try {
            for (int i = 0; i < submitterCount; i++) {
                submitters.submit(() -> {
                    barrier.await();
                    concurrentQueue.execute(executed::countDown, executed::countDown);
                    submitted.countDown();
                    return null;
                });
            }
            submitters.shutdown();
            assertTrue(submitted.await(3, TimeUnit.SECONDS), "并发提交不得因锁未释放而阻塞");
            assertTrue(executed.await(3, TimeUnit.SECONDS), "提交的任务必须全部执行");
        } finally {
            submitters.shutdownNow();
        }
    }

    @Test
    void closeReleasesLockForOtherSubmitters() throws Exception {
        SerialQueue closedQueue = new SerialQueue(new ManualMicroTaskExecutor());
        CountDownLatch rejected = new CountDownLatch(1);

        closedQueue.close();

        Thread submitter = Thread.ofVirtual().start(
                () -> closedQueue.execute(() -> {}, rejected::countDown));

        assertTrue(rejected.await(3, TimeUnit.SECONDS), "关闭后其他线程提交必须立即得到拒绝回调");
        submitter.join(3000);
    }

    @Test
    void rejectionReleasesLockForOtherSubmitters() throws Exception {
        VirtualThreadMicroTaskExecutor limited =
                VirtualThreadMicroTaskExecutor.ofLimited(1, 0, 0, "serial-queue-limited-test", false);
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        limited.submit(() -> {
            occupied.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, signal -> {});
        assertTrue(occupied.await(3, TimeUnit.SECONDS), "占位任务必须持有唯一许可");

        SerialQueue rejectedQueue = new SerialQueue(limited);
        CountDownLatch rejected = new CountDownLatch(1);
        rejectedQueue.execute(() -> {}, rejected::countDown);
        assertTrue(rejected.await(3, TimeUnit.SECONDS), "执行器拒绝时任务必须走拒绝回调");

        CountDownLatch secondRejected = new CountDownLatch(1);
        Thread submitter = Thread.ofVirtual().start(
                () -> rejectedQueue.execute(() -> {}, secondRejected::countDown));

        assertTrue(secondRejected.await(3, TimeUnit.SECONDS), "拒绝处理后锁必须释放，其他线程提交不得阻塞");
        submitter.join(3000);
        release.countDown();
    }
}