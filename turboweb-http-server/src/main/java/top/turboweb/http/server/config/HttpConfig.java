package top.turboweb.http.server.config;

import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import top.turboweb.http.orchestrator.parser.v2.HttpBodyFeed;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * http请求应用配置类（不可变），只包含与http请求应用相关的纯参数配置：
 * 请求串行化开关、错误页堆栈回显开关、缺省字符集、请求体背压窗口、表单落盘阈值、
 * session回收参数与http调度器限流参数。
 * <p>
 * 协议编解码、线程、连接数等服务器层配置见 {@link ServerConfig}；
 * 中间件、session管理器等组件对象不属于配置，由 HttpApplication 的建造者持有。
 * <p>
 * 通过建造者模式构建，参数校验前置到 {@link Builder} 的链式方法中，非法参数立即抛出异常。
 *
 * <pre>{@code
 * HttpConfig config = HttpConfig.builder()
 *         .maxInFlightResponses(16)
 *         .sessionMaxNotUseTime(1800000)
 *         .build();
 * }</pre>
 */
public final class HttpConfig {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(HttpConfig.class);

    /**
     * 单连接在途请求数上限：请求游标与写出游标的差值在派发时超过即断连，
     * 防止管线化积压或永不终结的响应（如SSE）使定序缓冲无界增长
     */
    private final int maxInFlightResponses;

    /**
     * 500 错误页是否回显完整异常栈
     */
    private final boolean showExceptionStack;

    /**
     * session检查时间间隔
     */
    private final long sessionCheckTime;

    /**
     * session最大不活跃时间
     */
    private final long sessionMaxNotUseTime;

    /**
     * 触发session检查的阈值
     */
    private final long sessionCheckThreshold;

    /**
     * 调度器是否开启限流
     */
    private final boolean enableHttpSchedulerLimit;

    /**
     * 调度器限流数量
     */
    private final int httpSchedulerLimitCount;

    /**
     * 可以进入等待的线程数量
     */
    private final int httpSchedulerLimitCacheThread;

    /**
     * 线程池限流超时时间
     */
    private final long httpSchedulerLimitTimeout;

    /**
     * 缺省字符集：请求体解码在请求头未声明 charset 时回落到它；
     * URL 路径参数解码与响应文本、文件名、Cookie 值的编码恒取它，不受请求头声明影响
     */
    private final Charset defaultCharset;

    /**
     * 请求体喂入的背压窗口（交付份数）：订阅时请求窗口份，每份消化凭据正常完成后补订一份，
     * 窗口 1 退化为停等，缺省 {@link HttpBodyFeed#DEFAULT_WINDOW}
     */
    private final int bodyFeedWindow;

    /**
     * 表单解析器的磁盘驻留字节阈值：上传段与长字段在阈值内驻留内存，超出的转临时文件，
     * 由内容对象在请求处理结束时统一回收，缺省 {@link DefaultHttpDataFactory#MINSIZE}
     */
    private final long formMinSize;

    private HttpConfig(Builder builder) {
        this.maxInFlightResponses = builder.maxInFlightResponses;
        this.showExceptionStack = builder.showExceptionStack;
        this.sessionCheckTime = builder.sessionCheckTime;
        this.sessionMaxNotUseTime = builder.sessionMaxNotUseTime;
        this.sessionCheckThreshold = builder.sessionCheckThreshold;
        this.enableHttpSchedulerLimit = builder.enableHttpSchedulerLimit;
        this.httpSchedulerLimitCount = builder.httpSchedulerLimitCount;
        this.httpSchedulerLimitCacheThread = builder.httpSchedulerLimitCacheThread;
        this.httpSchedulerLimitTimeout = builder.httpSchedulerLimitTimeout;
        this.defaultCharset = builder.defaultCharset;
        this.bodyFeedWindow = builder.bodyFeedWindow;
        this.formMinSize = builder.formMinSize;
    }

    /**
     * 创建配置构建器，各字段初始为默认值
     */
    public static Builder builder() {
        return new Builder();
    }

    public int getMaxInFlightResponses() {
        return maxInFlightResponses;
    }

    public boolean isShowExceptionStack() {
        return showExceptionStack;
    }

    public long getSessionCheckTime() {
        return sessionCheckTime;
    }

    public long getSessionMaxNotUseTime() {
        return sessionMaxNotUseTime;
    }

    public long getSessionCheckThreshold() {
        return sessionCheckThreshold;
    }

    public boolean isEnableHttpSchedulerLimit() {
        return enableHttpSchedulerLimit;
    }

    public int getHttpSchedulerLimitCount() {
        return httpSchedulerLimitCount;
    }

    public int getHttpSchedulerLimitCacheThread() {
        return httpSchedulerLimitCacheThread;
    }

    public long getHttpSchedulerLimitTimeout() {
        return httpSchedulerLimitTimeout;
    }

    public Charset getDefaultCharset() {
        return defaultCharset;
    }

    public int getBodyFeedWindow() {
        return bodyFeedWindow;
    }

    public long getFormMinSize() {
        return formMinSize;
    }

    /**
     * {@link HttpConfig} 的建造者，链式方法名与配置字段同名，
     * 非法参数立即抛出 {@link IllegalArgumentException}。
     */
    public static final class Builder {

        private int maxInFlightResponses = 8;

        private boolean showExceptionStack = false;

        private long sessionCheckTime = 300000;

        private long sessionMaxNotUseTime = 1800000;

        private long sessionCheckThreshold = 256;

        private boolean enableHttpSchedulerLimit = false;

        private int httpSchedulerLimitCount = 10000;

        private int httpSchedulerLimitCacheThread = 2000;

        private long httpSchedulerLimitTimeout = 500;

        private Charset defaultCharset = StandardCharsets.UTF_8;

        private int bodyFeedWindow = HttpBodyFeed.DEFAULT_WINDOW;

        private long formMinSize = DefaultHttpDataFactory.MINSIZE;

        private Builder() {
        }

        /**
         * 设置单连接在途请求数上限，必须大于0
         *
         * @param maxInFlightResponses 在途请求数上限
         */
        public Builder maxInFlightResponses(int maxInFlightResponses) {
            if (maxInFlightResponses < 1) {
                throw new IllegalArgumentException("maxInFlightResponses must be > 0");
            }
            this.maxInFlightResponses = maxInFlightResponses;
            return this;
        }

        /**
         * 是否在 500 错误页回显完整异常栈，默认关闭；
         * 关闭时只回显异常类型与异常消息，开启后附带完整栈与 Caused by 链
         *
         * @param showExceptionStack true回显
         */
        public Builder showExceptionStack(boolean showExceptionStack) {
            this.showExceptionStack = showExceptionStack;
            return this;
        }

        /**
         * 设置session检查间隔
         *
         * @param sessionCheckTime session检查间隔，单位ms，必须大于等于1000
         */
        public Builder sessionCheckTime(long sessionCheckTime) {
            if (sessionCheckTime < 1000) {
                throw new IllegalArgumentException("sessionCheckTime must be >= 1000");
            }
            this.sessionCheckTime = sessionCheckTime;
            return this;
        }

        /**
         * 设置session最大不活跃时间
         *
         * @param sessionMaxNotUseTime session最大不活跃时间，单位ms，必须大于等于1000；
         *                             小于60000时记录警告，会话可能过早被回收
         */
        public Builder sessionMaxNotUseTime(long sessionMaxNotUseTime) {
            if (sessionMaxNotUseTime < 1000) {
                throw new IllegalArgumentException("sessionMaxNotUseTime must be >= 1000");
            }
            if (sessionMaxNotUseTime < 60_000) {
                log.warn("sessionMaxNotUseTime is less than 60000 ms, sessions may expire too quickly: {}",
                        sessionMaxNotUseTime);
            }
            this.sessionMaxNotUseTime = sessionMaxNotUseTime;
            return this;
        }

        /**
         * 设置触发session检查的阈值
         *
         * @param sessionCheckThreshold 阈值，必须大于0
         */
        public Builder sessionCheckThreshold(long sessionCheckThreshold) {
            if (sessionCheckThreshold < 1) {
                throw new IllegalArgumentException("sessionCheckThreshold must be > 0");
            }
            this.sessionCheckThreshold = sessionCheckThreshold;
            return this;
        }

        /**
         * 调度器是否开启限流
         *
         * @param enableHttpSchedulerLimit true开启
         */
        public Builder enableHttpSchedulerLimit(boolean enableHttpSchedulerLimit) {
            this.enableHttpSchedulerLimit = enableHttpSchedulerLimit;
            return this;
        }

        /**
         * 调度器限流数量
         *
         * @param httpSchedulerLimitCount 限流数量，必须大于等于0
         */
        public Builder httpSchedulerLimitCount(int httpSchedulerLimitCount) {
            if (httpSchedulerLimitCount < 0) {
                throw new IllegalArgumentException("httpSchedulerLimitCount must be >= 0");
            }
            this.httpSchedulerLimitCount = httpSchedulerLimitCount;
            return this;
        }

        /**
         * 可以进入等待的线程数量
         *
         * @param httpSchedulerLimitCacheThread 线程数量，必须大于等于0
         */
        public Builder httpSchedulerLimitCacheThread(int httpSchedulerLimitCacheThread) {
            if (httpSchedulerLimitCacheThread < 0) {
                throw new IllegalArgumentException("httpSchedulerLimitCacheThread must be >= 0");
            }
            this.httpSchedulerLimitCacheThread = httpSchedulerLimitCacheThread;
            return this;
        }

        /**
         * 线程池限流超时时间
         *
         * @param httpSchedulerLimitTimeout 超时时间，单位ms，必须大于等于0
         */
        public Builder httpSchedulerLimitTimeout(long httpSchedulerLimitTimeout) {
            if (httpSchedulerLimitTimeout < 0) {
                throw new IllegalArgumentException("httpSchedulerLimitTimeout must be >= 0");
            }
            this.httpSchedulerLimitTimeout = httpSchedulerLimitTimeout;
            return this;
        }

        /**
         * 缺省字符集，默认UTF-8。请求体解码在请求头Content-Type未声明charset时回落到它；
         * URL路径参数解码与响应文本、文件名、Cookie值的编码恒取它，不受请求头声明影响
         *
         * @param defaultCharset 字符集，为null立即抛出 {@link NullPointerException}
         */
        public Builder defaultCharset(Charset defaultCharset) {
            this.defaultCharset = Objects.requireNonNull(defaultCharset, "defaultCharset can not be null");
            return this;
        }

        /**
         * 请求体喂入的背压窗口（交付份数），必须大于等于1：订阅时请求窗口份，
         * 每份消化凭据正常完成后补订一份，始终有窗口份交付在途，窗口 1 退化为停等，
         * 缺省 {@link HttpBodyFeed#DEFAULT_WINDOW}
         *
         * @param bodyFeedWindow 背压窗口，小于1立即抛出 {@link IllegalArgumentException}
         */
        public Builder bodyFeedWindow(int bodyFeedWindow) {
            if (bodyFeedWindow < 1) {
                throw new IllegalArgumentException("bodyFeedWindow must be >= 1");
            }
            this.bodyFeedWindow = bodyFeedWindow;
            return this;
        }

        /**
         * 表单解析器的磁盘驻留字节阈值，必须大于0：上传段与长字段在阈值内驻留内存，
         * 超出的转临时文件，由内容对象在请求处理结束时统一回收，
         * 缺省 {@link DefaultHttpDataFactory#MINSIZE}
         *
         * @param formMinSize 磁盘驻留字节阈值，小于1立即抛出 {@link IllegalArgumentException}
         */
        public Builder formMinSize(long formMinSize) {
            if (formMinSize < 1) {
                throw new IllegalArgumentException("formMinSize must be > 0");
            }
            this.formMinSize = formMinSize;
            return this;
        }

        /**
         * 构建不可变的配置对象
         */
        public HttpConfig build() {
            return new HttpConfig(this);
        }
    }
}
