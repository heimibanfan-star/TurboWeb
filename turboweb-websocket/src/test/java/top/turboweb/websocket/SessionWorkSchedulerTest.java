package top.turboweb.websocket;

import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SessionWorkScheduler} 的顺序、独立性、过载丢弃与关闭语义：以手动推进的执行器替身控制执行时机，
 * 逐帧核对执行结果与引用归还；提交方在提交后立即释放自持引用，与入站处理器的引用口径一致。
 */
class SessionWorkSchedulerTest {

    private final ManualMicroTaskExecutor executor = new ManualMicroTaskExecutor();

    private final List<String> events = new ArrayList<>();

    private final SessionWorkScheduler scheduler = new SessionWorkScheduler(executor, recorder());

    @Test
    void framesRunInSubmissionOrderOneAtATime() {
        TextWebSocketFrame first = frame("first");
        TextWebSocketFrame second = frame("second");
        submit(scheduler, first);
        submit(scheduler, second);

        assertEquals(1, executor.pendingTasks(), "同一调度器同一时刻只允许一个帧在途");
        assertEquals(1, first.refCnt(), "在途帧持有调度器自持的引用");
        assertEquals(1, second.refCnt(), "排队帧持有调度器自持的引用");
        assertTrue(events.isEmpty(), "帧在推进前不得执行");

        executor.runNext();
        assertEquals(List.of("first"), events);
        assertEquals(0, first.refCnt(), "执行完毕归还调度器自持的引用");
        assertEquals(1, executor.pendingTasks(), "前一个帧结束后才提交下一个");

        executor.runNext();
        assertEquals(List.of("first", "second"), events);
        assertEquals(0, second.refCnt());
        assertEquals(0, executor.pendingTasks());
    }

    @Test
    void separateSchedulersRunIndependently() {
        SessionWorkScheduler other = new SessionWorkScheduler(executor, recorder());
        TextWebSocketFrame first = frame("first");
        TextWebSocketFrame second = frame("second");

        submit(scheduler, first);
        submit(other, second);

        assertEquals(2, executor.pendingTasks(), "不同调度器各自独立提交，互不等待");
        executor.runNext();
        executor.runNext();
        assertEquals(List.of("first", "second"), events);
    }

    @Test
    void failingFrameDoesNotStopScheduler() {
        SessionWorkScheduler throwing = new SessionWorkScheduler(executor, frame -> {
            if ("boom".equals(((TextWebSocketFrame) frame).text())) {
                throw new IllegalStateException("boom");
            }
            events.add(((TextWebSocketFrame) frame).text());
        });
        TextWebSocketFrame first = frame("boom");
        TextWebSocketFrame second = frame("second");
        submit(throwing, first);
        submit(throwing, second);

        assertThrows(IllegalStateException.class, executor::runNext);
        executor.runNext();

        assertEquals(List.of("second"), events, "前一帧抛异常不阻断后续帧");
        assertEquals(0, first.refCnt(), "抛异常的帧同样归还引用");
        assertEquals(0, second.refCnt());
    }

    @Test
    void executorRejectionDropsNotStartedFrames() {
        TextWebSocketFrame first = frame("first");
        TextWebSocketFrame second = frame("second");
        TextWebSocketFrame third = frame("third");
        submit(scheduler, first);
        submit(scheduler, second);
        submit(scheduler, third);

        executor.accept = false;
        executor.runNext();

        assertEquals(List.of("first"), events, "执行器拒绝受理时未开始的帧全部丢弃");
        assertEquals(0, first.refCnt());
        assertEquals(0, second.refCnt(), "积压帧随拒绝一并归还引用");
        assertEquals(0, third.refCnt());
        assertEquals(0, executor.pendingTasks());
    }

    @Test
    void schedulerResetsAfterRejection() {
        submit(scheduler, frame("first"));
        submit(scheduler, frame("second"));
        submit(scheduler, frame("third"));

        executor.accept = false;
        executor.runNext();

        executor.accept = true;
        TextWebSocketFrame fourth = frame("fourth");
        submit(scheduler, fourth);

        assertEquals(1, executor.pendingTasks(), "拒绝后调度器复位，可以继续受理新帧");
        executor.runNext();
        assertEquals(List.of("first", "fourth"), events, "被拒绝的帧不得残留并重复执行");
        assertEquals(0, fourth.refCnt());
        assertEquals(0, executor.pendingTasks(), "被拒绝的帧不得残留在队列中再次提交");
    }

    @Test
    void lockIsReleasedAfterEachCriticalSection() throws Exception {
        TextWebSocketFrame first = frame("first");
        submit(scheduler, first);

        assertSubmitFromOtherThreadCompletes("调度后");

        executor.runNext();

        assertSubmitFromOtherThreadCompletes("推进后");

        executor.accept = false;
        executor.runNext();

        assertSubmitFromOtherThreadCompletes("拒绝后");

        assertEquals(List.of("first", "from-other-thread"), events, "拒绝后未开始的帧不得执行");
    }

    /**
     * 在另一线程提交一帧，验证上一个临界区结束后锁已释放；提交方引用随即归还。
     *
     * @param phase 阶段名，作为断言失败时的说明
     */
    private void assertSubmitFromOtherThreadCompletes(String phase) throws Exception {
        CountDownLatch submitted = new CountDownLatch(1);
        Thread submitter = Thread.ofVirtual().start(() -> {
            TextWebSocketFrame frame = frame("from-other-thread");
            scheduler.schedule(frame);
            frame.release();
            submitted.countDown();
        });
        assertTrue(submitted.await(3, TimeUnit.SECONDS), phase + "锁未释放，其他线程提交被阻塞");
        submitter.join(3000);
    }

    @Test
    void closeIsIdempotentAndDropsLaterFrames() throws Exception {
        TextWebSocketFrame late = frame("late");
        scheduler.close();
        scheduler.close();

        assertSubmitFromOtherThreadCompletes("关闭后");

        scheduler.schedule(late);

        assertEquals(1, late.refCnt(), "关闭后提交的帧只归还调度器自持的引用");
        assertEquals(0, executor.pendingTasks());
        assertTrue(events.isEmpty());
        late.release();
    }

    @Test
    void closeDropsPendingFramesAndLetsInFlightFrameFinish() {
        TextWebSocketFrame first = frame("first");
        TextWebSocketFrame second = frame("second");
        submit(scheduler, first);
        submit(scheduler, second);

        scheduler.close();

        assertEquals(0, second.refCnt(), "挂起的待执行帧随关闭归还引用");
        assertEquals(1, executor.pendingTasks(), "在途帧不受关闭影响");

        executor.runNext();

        assertEquals(List.of("first"), events, "关闭后挂起帧不执行，在途帧照常执行完毕");
        assertEquals(0, first.refCnt());
        assertEquals(0, executor.pendingTasks(), "关闭后不再推进队列");
    }

    @Test
    void fullPendingQueueDropsNewFrame() {
        SessionWorkScheduler bounded = new SessionWorkScheduler(executor, 1, recorder());
        TextWebSocketFrame inFlight = frame("in-flight");
        TextWebSocketFrame queued = frame("queued");
        TextWebSocketFrame overflow = frame("overflow");
        submit(bounded, inFlight);
        submit(bounded, queued);
        bounded.schedule(overflow);

        assertEquals(1, overflow.refCnt(), "队列已满时新到帧不排队，调度器自持的引用已归还");
        overflow.release();
        assertEquals(1, queued.refCnt(), "排队中的帧仍持有调度器自持的引用");
        assertEquals(1, executor.pendingTasks());

        executor.runNext();
        executor.runNext();
        assertEquals(List.of("in-flight", "queued"), events, "溢出帧不得执行");
        assertEquals(0, inFlight.refCnt());
        assertEquals(0, queued.refCnt());
    }

    @Test
    void nonPositiveCapacityFallsBackToDefault() {
        for (int cacheSize : new int[]{0, -1}) {
            SessionWorkScheduler defaulted = new SessionWorkScheduler(executor, cacheSize, recorder());
            TextWebSocketFrame inFlight = frame("in-flight");
            submit(defaulted, inFlight);
            List<TextWebSocketFrame> queued = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                TextWebSocketFrame frame = frame("queued-" + i);
                submit(defaulted, frame);
                queued.add(frame);
            }
            TextWebSocketFrame overflow = frame("overflow");
            defaulted.schedule(overflow);

            assertEquals(1, overflow.refCnt(), "默认容量为 32，第 33 个积压帧不排队");
            overflow.release();

            defaulted.close();
            assertEquals(1, inFlight.refCnt(), "在途帧不受关闭影响");

            executor.runNext();

            assertEquals(0, inFlight.refCnt(), "在途帧执行完毕后归还引用");
            for (TextWebSocketFrame frame : queued) {
                assertEquals(0, frame.refCnt(), "关闭归还全部积压帧的引用");
            }
            assertEquals(0, executor.pendingTasks(), "关闭并排在途帧后不得残留任务");
        }
    }

    @Test
    void rejectsNullArguments() {
        assertThrows(NullPointerException.class, () -> new SessionWorkScheduler(null, recorder()));
        assertThrows(NullPointerException.class, () -> new SessionWorkScheduler(executor, null));
        assertThrows(NullPointerException.class, () -> scheduler.schedule(null));
    }

    @Test
    void consumerReceivesSubmittedFrameInstance() {
        AtomicReference<WebSocketFrame> received = new AtomicReference<>();
        SessionWorkScheduler capturing = new SessionWorkScheduler(executor, received::set);
        TextWebSocketFrame frame = frame("same");

        submit(capturing, frame);
        executor.runNext();

        assertSame(frame, received.get(), "执行体收到的必须是提交时的同一帧对象");
        assertEquals(0, frame.refCnt());
    }

    @Test
    void consumerFailureLeavesSchedulerAccepting() {
        SessionWorkScheduler throwing = new SessionWorkScheduler(executor, frame -> {
            if ("boom".equals(((TextWebSocketFrame) frame).text())) {
                throw new IllegalStateException("boom");
            }
            events.add(((TextWebSocketFrame) frame).text());
        });
        TextWebSocketFrame boom = frame("boom");
        submit(throwing, boom);

        assertThrows(IllegalStateException.class, executor::runNext);

        TextWebSocketFrame after = frame("after");
        submit(throwing, after);
        assertEquals(1, executor.pendingTasks(), "异常后调度器继续受理新帧");
        executor.runNext();

        assertEquals(List.of("after"), events);
        assertEquals(0, boom.refCnt());
        assertEquals(0, after.refCnt());
    }

    @Test
    void consumerMayScheduleAnotherFrame() {
        List<String> order = new ArrayList<>();
        AtomicReference<SessionWorkScheduler> schedulerRef = new AtomicReference<>();
        schedulerRef.set(new SessionWorkScheduler(executor, inbound -> {
            String text = ((TextWebSocketFrame) inbound).text();
            order.add(text);
            if ("first".equals(text)) {
                TextWebSocketFrame nested = frame("nested");
                schedulerRef.get().schedule(nested);
                nested.release();
            }
        }));
        TextWebSocketFrame first = frame("first");

        submit(schedulerRef.get(), first);
        executor.runNext();

        assertEquals(List.of("first"), order);
        assertEquals(1, executor.pendingTasks(), "回调内提交的帧进入待执行队列");
        executor.runNext();

        assertEquals(List.of("first", "nested"), order, "回调内提交的帧排在当前帧之后执行");
        assertEquals(0, first.refCnt());
    }

    @Test
    void releaseFailureDoesNotAffectRemainingFrames() {
        SessionWorkScheduler target = new SessionWorkScheduler(executor, recorder());
        TextWebSocketFrame inFlight = frame("in-flight");
        TextWebSocketFrame brokenPending = brokenFrame("broken-pending");
        TextWebSocketFrame healthyPending = frame("healthy-pending");
        submit(target, inFlight);
        target.schedule(brokenPending);
        submit(target, healthyPending);

        target.close();

        assertEquals(0, healthyPending.refCnt(), "一帧归还失败不影响其余挂起帧归还引用");
        assertEquals(1, executor.pendingTasks(), "在途帧不受关闭影响");

        executor.runNext();

        assertEquals(0, inFlight.refCnt());
        assertEquals(0, executor.pendingTasks());

        TextWebSocketFrame brokenInbound = brokenFrame("broken-inbound");
        TextWebSocketFrame healthyInbound = frame("healthy-inbound");
        target.schedule(brokenInbound);
        target.schedule(healthyInbound);

        assertEquals(1, healthyInbound.refCnt(), "已关闭时新到帧只归还调度器自持的引用，提交方引用仍持有");
        healthyInbound.release();
        assertEquals(0, healthyInbound.refCnt());
    }

    /**
     * 构造一帧归还引用必定抛异常的文本帧，用于探针丢弃路径的逐帧兜底。
     */
    private static TextWebSocketFrame brokenFrame(String text) {
        return new TextWebSocketFrame(text) {
            @Override
            public boolean release() {
                throw new IllegalStateException("release failed");
            }
        };
    }

    @Test
    void consumerMayCloseAndDropsPendingFrames() {
        List<String> order = new ArrayList<>();
        AtomicReference<SessionWorkScheduler> schedulerRef = new AtomicReference<>();
        schedulerRef.set(new SessionWorkScheduler(executor, inbound -> {
            order.add(((TextWebSocketFrame) inbound).text());
            schedulerRef.get().close();
        }));
        TextWebSocketFrame first = frame("first");
        TextWebSocketFrame second = frame("second");
        submit(schedulerRef.get(), first);
        submit(schedulerRef.get(), second);

        executor.runNext();

        assertEquals(List.of("first"), order, "回调内关闭后挂起帧不再执行");
        assertEquals(0, second.refCnt(), "回调内关闭丢弃挂起帧并归还引用");
        assertEquals(0, executor.pendingTasks(), "关闭后不再提交挂起帧");
        assertEquals(0, first.refCnt());
    }

    /**
     * 提交一帧并模拟入站处理器返回后释放自持引用。
     */
    private void submit(SessionWorkScheduler target, TextWebSocketFrame frame) {
        target.schedule(frame);
        frame.release();
    }

    private Consumer<WebSocketFrame> recorder() {
        return frame -> events.add(((TextWebSocketFrame) frame).text());
    }

    private static TextWebSocketFrame frame(String text) {
        return new TextWebSocketFrame(text);
    }
}