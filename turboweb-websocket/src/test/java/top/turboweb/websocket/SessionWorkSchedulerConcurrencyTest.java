package top.turboweb.websocket;

import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import top.turboweb.concurrent.thread.ForkJoinMicroTaskExecutor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SessionWorkScheduler} 在真实多线程执行器下的并发行为：同一会话严格串行且保持提交顺序、
 * 不同会话互不阻塞、并发提交与关闭下每帧只执行一次且引用账目闭合、待执行队列在并发提交下不超容量。
 * <p>
 * 计数与顺序断言所用的阻塞点均在执行体内部，执行体返回后调度器才归还帧引用，故涉及引用计数的
 * 断言一律等待其归零的轮询，不依赖执行体内部计时的先后。
 * </p>
 */
class SessionWorkSchedulerConcurrencyTest {

    @Test
    void oneHundredFramesRunInSubmissionOrderWithoutOverlap() throws Exception {
        ForkJoinMicroTaskExecutor executor = ForkJoinMicroTaskExecutor.ofIsolated("scheduler-order", 4);
        try {
            int frameCount = 100;
            List<String> executed = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger active = new AtomicInteger();
            AtomicInteger maxActive = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(frameCount);
            SessionWorkScheduler scheduler = new SessionWorkScheduler(executor, frameCount + 1, frame -> {
                maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    executed.add(((TextWebSocketFrame) frame).text());
                } finally {
                    active.decrementAndGet();
                    done.countDown();
                }
            });
            List<TextWebSocketFrame> frames = new ArrayList<>();
            for (int i = 0; i < frameCount; i++) {
                TextWebSocketFrame frame = new TextWebSocketFrame(Integer.toString(i));
                frames.add(frame);
                scheduler.schedule(frame);
                frame.release();
            }

            assertTrue(done.await(10, TimeUnit.SECONDS), "全部帧应在超时前执行完毕");
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < frameCount; i++) {
                expected.add(Integer.toString(i));
            }
            assertEquals(expected, executed, "同一会话的帧必须按提交顺序执行");
            assertEquals(1, maxActive.get(), "同一时刻至多一个帧在途");
            assertTrue(awaitAllReleased(frames), "执行完毕后全部帧的引用必须归还");
        } finally {
            executor.close();
        }
    }

    @Test
    void separateSchedulersOnOneExecutorDoNotBlockEachOther() throws Exception {
        ForkJoinMicroTaskExecutor executor = ForkJoinMicroTaskExecutor.ofIsolated("scheduler-independent", 2);
        try {
            CountDownLatch blockedStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocked = new CountDownLatch(1);
            CountDownLatch blockedDone = new CountDownLatch(1);
            CountDownLatch freeDone = new CountDownLatch(1);
            SessionWorkScheduler blocked = new SessionWorkScheduler(executor, frame -> {
                blockedStarted.countDown();
                awaitQuietly(releaseBlocked, 30);
                blockedDone.countDown();
            });
            SessionWorkScheduler free = new SessionWorkScheduler(executor, frame -> freeDone.countDown());
            TextWebSocketFrame blockedFrame = new TextWebSocketFrame("blocked");
            blocked.schedule(blockedFrame);
            blockedFrame.release();
            assertTrue(blockedStarted.await(5, TimeUnit.SECONDS), "阻塞会话的帧应开始执行");

            TextWebSocketFrame freeFrame = new TextWebSocketFrame("free");
            free.schedule(freeFrame);
            freeFrame.release();

            assertTrue(freeDone.await(5, TimeUnit.SECONDS), "不同会话的帧不得被阻塞会话滞连");
            assertFalse(blockedDone.await(100, TimeUnit.MILLISECONDS), "阻塞会话此刻应仍在执行");

            releaseBlocked.countDown();

            assertTrue(blockedDone.await(5, TimeUnit.SECONDS), "阻塞解除后被执行帧应执行完毕");
            assertTrue(awaitAllReleased(List.of(blockedFrame, freeFrame)), "两个会话的帧引用都必须归还");
        } finally {
            executor.close();
        }
    }

    @Test
    void concurrentSubmittersRunEachFrameExactlyOnceSerially() throws Exception {
        ForkJoinMicroTaskExecutor executor = ForkJoinMicroTaskExecutor.ofIsolated("scheduler-concurrent", 4);
        try {
            int submitterCount = 4;
            int framesPerSubmitter = 50;
            int total = submitterCount * framesPerSubmitter;
            Map<String, AtomicInteger> executions = new ConcurrentHashMap<>();
            AtomicInteger active = new AtomicInteger();
            AtomicBoolean overlap = new AtomicBoolean();
            CountDownLatch done = new CountDownLatch(total);
            SessionWorkScheduler scheduler = new SessionWorkScheduler(executor, total + 4, frame -> {
                if (active.incrementAndGet() != 1) {
                    overlap.set(true);
                }
                try {
                    executions.computeIfAbsent(((TextWebSocketFrame) frame).text(), key -> new AtomicInteger())
                            .incrementAndGet();
                } finally {
                    active.decrementAndGet();
                    done.countDown();
                }
            });
            List<TextWebSocketFrame> frames = new CopyOnWriteArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> submitters = new ArrayList<>();
            for (int i = 0; i < submitterCount; i++) {
                int index = i;
                submitters.add(Thread.ofVirtual().start(() -> {
                    awaitQuietly(start, 10);
                    for (int j = 0; j < framesPerSubmitter; j++) {
                        TextWebSocketFrame frame = new TextWebSocketFrame(index + "-" + j);
                        frames.add(frame);
                        scheduler.schedule(frame);
                        frame.release();
                    }
                }));
            }
            start.countDown();
            for (Thread submitter : submitters) {
                submitter.join(10_000);
                assertFalse(submitter.isAlive(), "提交线程应在超时前结束");
            }

            assertTrue(done.await(10, TimeUnit.SECONDS), "全部帧应在超时前执行完毕");
            assertFalse(overlap.get(), "同一会话不得并发执行帧");
            assertEquals(total, executions.size(), "每一帧都必须被执行");
            executions.forEach((text, times) -> assertEquals(1, times.intValue(), "帧 " + text + " 的执行次数"));
            assertTrue(awaitAllReleased(frames), "执行完毕后全部帧的引用必须归还");
        } finally {
            executor.close();
        }
    }

    @Test
    void closeRacingWithSubmissionsAccountsEveryFrameExactlyOnce() throws Exception {
        ForkJoinMicroTaskExecutor executor = ForkJoinMicroTaskExecutor.ofIsolated("scheduler-close-race", 4);
        try {
            int submitterCount = 4;
            int framesPerSubmitter = 25;
            int total = submitterCount * framesPerSubmitter;
            Map<String, Integer> executions = new ConcurrentHashMap<>();
            AtomicInteger active = new AtomicInteger();
            AtomicBoolean overlap = new AtomicBoolean();
            SessionWorkScheduler scheduler = new SessionWorkScheduler(executor, total + 4, frame -> {
                if (active.incrementAndGet() != 1) {
                    overlap.set(true);
                }
                try {
                    executions.merge(((TextWebSocketFrame) frame).text(), 1, Integer::sum);
                } finally {
                    active.decrementAndGet();
                }
            });
            List<TextWebSocketFrame> frames = new CopyOnWriteArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> workers = new ArrayList<>();
            for (int i = 0; i < submitterCount; i++) {
                int index = i;
                workers.add(Thread.ofVirtual().start(() -> {
                    awaitQuietly(start, 10);
                    for (int j = 0; j < framesPerSubmitter; j++) {
                        TextWebSocketFrame frame = new TextWebSocketFrame(index + "-" + j);
                        frames.add(frame);
                        scheduler.schedule(frame);
                        frame.release();
                    }
                }));
            }
            workers.add(Thread.ofVirtual().start(() -> {
                awaitQuietly(start, 10);
                scheduler.close();
            }));
            start.countDown();
            for (Thread worker : workers) {
                worker.join(10_000);
                assertFalse(worker.isAlive(), "提交与关闭应在超时前结束");
            }

            assertTrue(awaitAllReleased(frames), "关闭后全部帧的引用必须归还完毕");
            assertFalse(overlap.get(), "同一会话不得并发执行帧");
            executions.forEach((text, times) -> assertEquals(1, times, "帧 " + text + " 的执行次数"));

            TextWebSocketFrame late = new TextWebSocketFrame("late");
            scheduler.schedule(late);
            assertEquals(1, late.refCnt(), "关闭后提交的帧只归还调度器自持的引用");
            late.release();
        } finally {
            executor.close();
        }
    }

    @Test
    void concurrentOverflowKeepsQueueAtCapacity() throws Exception {
        int capacity = 4;
        ManualMicroTaskExecutor executor = new ManualMicroTaskExecutor();
        List<String> executed = Collections.synchronizedList(new ArrayList<>());
        SessionWorkScheduler scheduler = new SessionWorkScheduler(executor, capacity,
                frame -> executed.add(((TextWebSocketFrame) frame).text()));
        TextWebSocketFrame inFlight = new TextWebSocketFrame("in-flight");
        scheduleAndRelease(scheduler, inFlight);

        int contenders = 8;
        List<TextWebSocketFrame> candidates = new CopyOnWriteArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < contenders; i++) {
            int index = i;
            threads.add(Thread.ofVirtual().start(() -> {
                awaitQuietly(start, 10);
                TextWebSocketFrame candidate = new TextWebSocketFrame("candidate-" + index);
                candidates.add(candidate);
                scheduler.schedule(candidate);
                candidate.release();
            }));
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join(10_000);
            assertFalse(thread.isAlive(), "提交线程应在超时前结束");
        }

        long queued = candidates.stream().filter(frame -> frame.refCnt() == 1).count();
        assertEquals(capacity, queued, "并发提交下待执行队列的受理上限即容量");
        assertEquals(contenders - capacity,
                candidates.stream().filter(frame -> frame.refCnt() == 0).count(),
                "溢出的帧归还全部引用");
        assertEquals(1, executor.pendingTasks(), "同一时刻只有一个帧被提交给执行器");

        for (int i = 0; i < capacity + 1; i++) {
            executor.runNext();
        }

        assertEquals(capacity + 1, executed.size());
        assertEquals(capacity + 1, new HashSet<>(executed).size(), "被丢弃的溢出帧不得执行");
        assertEquals(0, inFlight.refCnt());
        for (TextWebSocketFrame candidate : candidates) {
            assertEquals(0, candidate.refCnt());
        }
    }

    @Test
    void concurrentFirstSubmissionsYieldSingleInFlight() throws Exception {
        ManualMicroTaskExecutor executor = new ManualMicroTaskExecutor();
        List<String> executed = Collections.synchronizedList(new ArrayList<>());
        SessionWorkScheduler scheduler = new SessionWorkScheduler(executor,
                frame -> executed.add(((TextWebSocketFrame) frame).text()));
        TextWebSocketFrame first = new TextWebSocketFrame("first");
        TextWebSocketFrame second = new TextWebSocketFrame("second");
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> submitters = new ArrayList<>();
        for (TextWebSocketFrame frame : List.of(first, second)) {
            submitters.add(Thread.ofVirtual().start(() -> {
                awaitQuietly(start, 10);
                scheduler.schedule(frame);
                frame.release();
            }));
        }
        start.countDown();
        for (Thread submitter : submitters) {
            submitter.join(10_000);
            assertFalse(submitter.isAlive(), "提交线程应在超时前结束");
        }

        assertEquals(1, executor.pendingTasks(), "并发首帧只能有一个进入在途");
        executor.runNext();
        executor.runNext();

        assertEquals(2, executed.size());
        assertEquals(Set.of("first", "second"), new HashSet<>(executed), "并发提交的帧都必须执行");
        assertEquals(0, first.refCnt());
        assertEquals(0, second.refCnt());
    }

    /**
     * 等待锁存器完成，不因中断提前返回。
     */
    private static void awaitQuietly(CountDownLatch latch, long timeoutSeconds) {
        try {
            latch.await(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 轮询等待全部帧的引用计数归零：执行体返回后调度器才归还引用，归零时刻不早于执行体结束。
     */
    private static boolean awaitAllReleased(List<TextWebSocketFrame> frames) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            boolean allReleased = true;
            for (TextWebSocketFrame frame : frames) {
                if (frame.refCnt() != 0) {
                    allReleased = false;
                    break;
                }
            }
            if (allReleased) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }

    /**
     * 提交一帧并模拟入站处理器返回后释放自持引用。
     */
    private static void scheduleAndRelease(SessionWorkScheduler scheduler, TextWebSocketFrame frame) {
        scheduler.schedule(frame);
        frame.release();
    }
}