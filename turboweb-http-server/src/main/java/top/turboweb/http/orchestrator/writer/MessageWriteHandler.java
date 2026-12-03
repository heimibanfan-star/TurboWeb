package top.turboweb.http.orchestrator.writer;

import top.turboweb.http.connection.HttpConnection;
import top.turboweb.http.core.message.HttpResponseMessage;
import top.turboweb.server.application.ResourceProvider;

/**
 * 响应写出处理器契约：将一条响应消息异步写出到一条连接上，
 * 通过 {@link Callback} 向调用方报告写出结果。
 * <p>
 * {@link #write} 发起写出并返回，不必在返回前结束写出。回调恰好一次的保证由实现承担：
 * 实现须在写出终态（写出落定或决定忽略）恰好调用一次 {@link Callback}，
 * 不在同步执行片段里提前上报。以 {@link CallbackType#FINISHED} 报告本轮写出的正常结束
 * （成功或失败）；当响应被忽略、或连接属于长生命周期（无有限写出终态）时，
 * 以 {@link CallbackType#IGNORE} 报告一次忽略。回调错误参数在成功时为
 * {@code null}，在失败时携带具体的异常对象。
 * </p>
 * <p>
 * {@link #write} 在返回前同步抛出的异常由写出分发器兜底：分发器关闭连接后以
 * FINISHED 补报该异常。补报不去重——实现已上报后再同步抛出时，回调被调用两次。
 * 实现应自行完成写出收尾，不以抛出异常表达写出失败；需要向客户端返回失败时，
 * 应写出完整的错误响应并正常上报。
 * </p>
 */
public interface MessageWriteHandler {

    /**
     * 写出结果阶段。
     */
    enum CallbackType {
        /** 本轮写出已结束，成功或失败。 */
        FINISHED,
        /** 响应被忽略或连接为长生命周期，无有限写出终态。 */
        IGNORE
    }

    /**
     * 写出回调：报告本轮写出的结果。
     * <p>
     * 上报约定：实现须在写出终态如实上报且仅上报一次——正常结束、响应被忽略
     * 还是连接为长生命周期，均只上报一次。结果阶段 {@link CallbackType#FINISHED} 表示
     * 正常结束，随其上报的错误参数说明成败——{@code null} 表示写出成功，
     * 非 {@code null} 表示写出失败并携带具体异常对象；
     * {@link CallbackType#IGNORE} 表示响应被忽略或连接为长生命周期，
     * 其上错误参数恒为 {@code null}。
     * </p>
     * <p>
     * 唯一性由实现自己保证：实现未上报即从 {@link #write} 同步抛出时，
     * 写出分发器兜底补报一次失败；实现已上报后再同步抛出时，兜底上报与实现上报叠加，
     * 本回调被调用两次。
     * </p>
     */
    @FunctionalInterface
    interface Callback {

        /**
         * 上报本轮写出的结果。
         *
         * @param error 失败时的具体异常，成功或忽略时为 {@code null}
         * @param type  写出结果阶段
         */
        void onFinally(Throwable error, CallbackType type);
    }

    /**
     * 初始化处理器的资源来源。
     * <p>
     * 装配期调用一次，注入资源提供者供实现按需取用系统内置或自定义资源。
     * </p>
     *
     * @param resourceProvider 资源提供者，只读查询视图，不含释放操作
     */
    default void init(ResourceProvider resourceProvider) {
    }

    /**
     * 将一条响应消息异步写出到一条连接上。
     * <p>
     * 本方法不保证在返回前已结束写出，本轮写出的结果由实现经 {@link Callback}
     * 在写出终态上报。实现须自行保证上报恰好一次：同步执行片段只做消息组装与写出发起，
     * 回调挂在写出的异步终态上；写出失败时先关闭连接，再以 FINISHED 携带异常上报。
     * </p>
     * <p>
     * 本方法在返回前同步抛出异常时，由写出分发器关闭连接并以 FINISHED 补报该异常；
     * 分发器不判断实现是否已经上报，已上报后再抛出会造成两次上报。
     * 需要向客户端返回失败时，应写出完整的错误响应并正常上报，不以抛出异常代替。
     * </p>
     *
     * @param connection 目标连接，提供写出通道
     * @param message    待写出的响应消息
     * @param callback   写出回调，报告本轮写出的结果，不能为 {@code null}
     */
    void write(HttpConnection connection, HttpResponseMessage<?> message, Callback callback);
}