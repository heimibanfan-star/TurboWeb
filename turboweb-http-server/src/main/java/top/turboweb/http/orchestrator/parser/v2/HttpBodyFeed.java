package top.turboweb.http.orchestrator.parser.v2;

import io.netty.buffer.ByteBuf;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 请求体分块流到内容解析器的喂入桥：把热流的分块按到达顺序逐次交给解析器，
 * 收齐后收口输入并以凭据产出内容，供编排器在订阅回调内驱动解析、内容就位后再交接请求。
 *
 * <p><b>背压：</b>需求量按停等给出——订阅时请求一块，本块消化凭据正常完成后才续订下一块，
 * 同时等待的分块数上界为一，入站门的队列水位得以生效。消化凭据在解析器内部工作线程
 * 落定时，续订与下一块交付发生在该线程；解析器在交付线程上内联完成消化时，
 * 续订在交付循环内迭代承接，不产生递归。</p>
 *
 * <p><b>借用语义：</b>分块仅在交付回调内有效，本桥不 retain、不排队，
 * 原样交给 {@link HttpContentParser#offer(ByteBuf)}，由解析器在调用内拷贝所需字节，
 * 回调返回后分块由流释放。</p>
 *
 * <p><b>失败传播：</b>消化凭据异常完成时取消订阅（未交付分块由流释放）并以该原因落定内容凭据；
 * 请求体异常终止时以终止原因落定；内容凭据异常完成时以失败原因落定。
 * 落定的失败原因剥去完成异常包裹、保留原始类型，供异常处理器按类型匹配。</p>
 *
 * <p><b>资源归属：</b>本桥不销毁解析器，无论成败解析器的销毁归调用方收尾。</p>
 */
public final class HttpBodyFeed {

    private HttpBodyFeed() {
    }

    /**
     * 喂入请求体并以凭据取内容：逐块交付、收齐收口，内容落定时凭据正常完成，
     * 失败时凭据以原始原因异常完成。本方法不阻塞，订阅建立后即返回凭据，
     * 内容在解析器内部工作线程或请求体交付线程落定。
     *
     * @param parser 本次请求独占的内容解析器，不能为 {@code null}
     * @param body   请求体分块热流，不能为 {@code null}，单订阅
     * @return 内容凭据，正常完成时携带解析器产出的内容对象（无内容可产出时为 {@code null}），
     *         失败时以剥去完成异常包裹的原始原因异常完成
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     */
    public static CompletableFuture<Object> feedAsync(HttpContentParser parser, Flux<ByteBuf> body) {
        Objects.requireNonNull(parser, "parser can not be null");
        Objects.requireNonNull(body, "body can not be null");
        CompletableFuture<Object> content = new CompletableFuture<>();
        try {
            body.subscribe(new BaseSubscriber<>() {
                @Override
                protected void hookOnSubscribe(Subscription subscription) {
                    // 停等背压：先订一块，消化凭据完成后再续订
                    request(1);
                }

                @Override
                protected void hookOnNext(ByteBuf chunk) {
                    parser.offer(chunk).whenComplete((ignored, failure) -> {
                        if (failure != null) {
                            // 消化失败：终止订阅使未交付分块就地释放，失败原因落定凭据
                            cancel();
                            content.completeExceptionally(unwrap(failure));
                        } else {
                            request(1);
                        }
                    });
                }

                @Override
                protected void hookOnComplete() {
                    parser.parse().whenComplete((value, failure) -> {
                        if (failure != null) {
                            content.completeExceptionally(unwrap(failure));
                        } else {
                            content.complete(value);
                        }
                    });
                }

                @Override
                protected void hookOnError(Throwable failure) {
                    content.completeExceptionally(failure);
                }
            });
        } catch (Throwable failure) {
            // 订阅建立时同步抛出：以原始原因落定凭据，收尾归调用方
            content.completeExceptionally(unwrap(failure));
        }
        return content;
    }

    /**
     * 喂入请求体并阻塞取内容：逐块交付、收齐收口、在当前线程阻塞等待内容落定，
     * 须在允许阻塞的线程上调用（同步驱动路径或测试线程），不得在请求体交付线程上调用。
     * 异常按原始类型外抛：运行时异常与错误直抛，受检异常保留完成异常包裹。
     *
     * @param parser 本次请求独占的内容解析器，不能为 {@code null}
     * @param body   请求体分块热流，不能为 {@code null}，单订阅
     * @return 解析器产出的内容对象，无内容可产出时为 {@code null}
     * @throws NullPointerException 当任一参数为 {@code null} 时抛出
     * @throws RuntimeException     消化失败、请求体异常终止或解析失败时按原始原因外抛
     */
    public static Object feed(HttpContentParser parser, Flux<ByteBuf> body) {
        try {
            return feedAsync(parser, body).join();
        } catch (CompletionException ex) {
            // 解包完成异常，按原始类型外抛供异常处理器按类型匹配
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw ex;
        }
    }

    /** 剥去凭据回调对失败原因附加的完成异常包裹，保留原始异常类型。 */
    private static Throwable unwrap(Throwable failure) {
        if (failure instanceof CompletionException && failure.getCause() != null) {
            return failure.getCause();
        }
        return failure;
    }
}