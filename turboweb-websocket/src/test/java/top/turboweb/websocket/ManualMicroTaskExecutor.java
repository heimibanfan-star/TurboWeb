package top.turboweb.websocket;

import top.turboweb.concurrent.thread.MicroTaskExecutor;

import java.util.ArrayDeque;

/**
 * 手动推进的执行器替身：受理的提交按顺序暂存，由用例显式取出执行，
 * 用于控制任务执行时机并观察任务之间的顺序与并发关系。
 * <p>
 * {@link #accept} 置为 false 时模拟任务未被受理：任务不暂存，收尾回调携带
 * {@link MicroTaskExecutor.FinallyType#NOT_ACCEPT} 在提交线程同步发出。
 * </p>
 */
final class ManualMicroTaskExecutor implements MicroTaskExecutor {

    /**
     * 已受理、等待用例推进执行的任务
     */
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

    /**
     * 与任务一一对应的收尾回调
     */
    private final ArrayDeque<FinallyHandler> finallyHandlers = new ArrayDeque<>();

    /**
     * 是否受理提交
     */
    boolean accept = true;

    @Override
    public void submit(Runnable task, FinallyHandler finallyHandler) {
        if (!accept) {
            finallyHandler.onFinally(
                    new FinallySignal(FinallySignal.CallbackThread.SUBMITTER, FinallyType.NOT_ACCEPT));
            return;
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