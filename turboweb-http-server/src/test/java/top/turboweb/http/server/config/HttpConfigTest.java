package top.turboweb.http.server.config;

import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.http.orchestrator.parser.v2.HttpBodyFeed;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpConfig} 的默认值与建造者校验矩阵（spec §5：server/config）。
 *
 * <p>与 {@link ServerConfigTest} 同风格：校验前置在链式方法里"立即抛出"，因此每个非法参数
 * 单独成例，并断言精确消息——消息是校验分支的可观测指纹，只断言异常类型时，把 `<` 改成
 * `<=`、或把消息文案写错，用例都不会红。
 */
class HttpConfigTest {

    @Test
    @DisplayName("默认值符合约定")
    void defaults() {
        HttpConfig config = HttpConfig.builder().build();

        assertEquals(8, config.getMaxInFlightResponses(), "单连接在途请求数上限默认8");
        assertFalse(config.isShowExceptionStack(), "默认不在错误页回显异常栈");
        assertEquals(300000L, config.getSessionCheckTime());
        assertEquals(1800000L, config.getSessionMaxNotUseTime());
        assertEquals(256L, config.getSessionCheckThreshold());
        assertFalse(config.isEnableHttpSchedulerLimit(), "默认关闭调度器限流");
        assertEquals(10000, config.getHttpSchedulerLimitCount());
        assertEquals(2000, config.getHttpSchedulerLimitCacheThread());
        assertEquals(500L, config.getHttpSchedulerLimitTimeout());
        assertEquals(java.nio.charset.StandardCharsets.UTF_8, config.getDefaultCharset(), "缺省字符集默认UTF-8");
        assertEquals(HttpBodyFeed.DEFAULT_WINDOW, config.getBodyFeedWindow(), "请求体背压窗口默认取喂入桥缺省窗口");
        assertEquals(DefaultHttpDataFactory.MINSIZE, config.getFormMinSize(), "表单落盘阈值默认取Netty数据工厂缺省值");
    }

    @Test
    @DisplayName("defaultCharset 判空即抛且合法值原样承载")
    void defaultCharsetCarriedAndNullRejected() {
        HttpConfig config = HttpConfig.builder()
                .defaultCharset(java.nio.charset.Charset.forName("GBK"))
                .build();
        assertEquals(java.nio.charset.Charset.forName("GBK"), config.getDefaultCharset());

        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> HttpConfig.builder().defaultCharset(null));
        assertEquals("defaultCharset can not be null", ex.getMessage());
    }

    @Test
    @DisplayName("maxInFlightResponses 必须大于0")
    void maxInFlightResponsesFloor() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().maxInFlightResponses(0));
        assertEquals("maxInFlightResponses must be > 0", ex.getMessage());
        assertDoesNotThrow(() -> HttpConfig.builder().maxInFlightResponses(1));
    }

    @Test
    @DisplayName("HS-1 回归：sessionCheckTime 边界消息与判定一致（大于等于1000）")
    void sessionCheckTimeFloor() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().sessionCheckTime(999L));
        assertEquals("sessionCheckTime must be >= 1000", ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> HttpConfig.builder().sessionCheckTime(0L));
        // 判据 `< 1000`：边界 1000 合法（含），消息与 javadoc 同口径"大于等于1000"
        assertDoesNotThrow(() -> HttpConfig.builder().sessionCheckTime(1000L));
    }

    @Test
    @DisplayName("sessionMaxNotUseTime 必须大于等于1000，负值一律拒绝")
    void sessionMaxNotUseTimeFloor() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().sessionMaxNotUseTime(999L));
        assertEquals("sessionMaxNotUseTime must be >= 1000", ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> HttpConfig.builder().sessionMaxNotUseTime(0L));
        assertThrows(IllegalArgumentException.class, () -> HttpConfig.builder().sessionMaxNotUseTime(-1L));
        // 判据 `< 1000`：边界 1000 合法（含）
        assertDoesNotThrow(() -> HttpConfig.builder().sessionMaxNotUseTime(1000L));
    }

    @Test
    @DisplayName("sessionMaxNotUseTime 低于一分钟不拒绝，仅告警，取值原样承载")
    void sessionMaxNotUseTimeBelowOneMinuteAccepted() {
        assertDoesNotThrow(() -> HttpConfig.builder().sessionMaxNotUseTime(59_999L));
        assertEquals(59_999L,
                HttpConfig.builder().sessionMaxNotUseTime(59_999L).build().getSessionMaxNotUseTime());
    }

    @Test
    @DisplayName("sessionCheckThreshold 必须大于0")
    void sessionCheckThresholdFloor() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().sessionCheckThreshold(0L));
        assertEquals("sessionCheckThreshold must be > 0", ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> HttpConfig.builder().sessionCheckThreshold(-1L));
        assertDoesNotThrow(() -> HttpConfig.builder().sessionCheckThreshold(1L));
    }

    @Test
    @DisplayName("HS-2 回归：httpSchedulerLimitCount 校验消息文案口径（大于等于0）")
    void httpSchedulerLimitCountNonNegative() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().httpSchedulerLimitCount(-1));
        assertEquals("httpSchedulerLimitCount must be >= 0", ex.getMessage());
        assertDoesNotThrow(() -> HttpConfig.builder().httpSchedulerLimitCount(0));
    }

    @Test
    @DisplayName("HS-2 回归：httpSchedulerLimitCacheThread 校验消息文案口径（大于等于0）")
    void httpSchedulerLimitCacheThreadNonNegative() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().httpSchedulerLimitCacheThread(-1));
        assertEquals("httpSchedulerLimitCacheThread must be >= 0", ex.getMessage());
        assertDoesNotThrow(() -> HttpConfig.builder().httpSchedulerLimitCacheThread(0));
    }

    @Test
    @DisplayName("HS-2 回归：httpSchedulerLimitTimeout 校验消息文案口径（大于等于0）")
    void httpSchedulerLimitTimeoutNonNegative() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().httpSchedulerLimitTimeout(-1L));
        assertEquals("httpSchedulerLimitTimeout must be >= 0", ex.getMessage());
        assertDoesNotThrow(() -> HttpConfig.builder().httpSchedulerLimitTimeout(0L));
    }

    @Test
    @DisplayName("bodyFeedWindow 必须大于等于1")
    void bodyFeedWindowFloor() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().bodyFeedWindow(0));
        assertEquals("bodyFeedWindow must be >= 1", ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> HttpConfig.builder().bodyFeedWindow(-1));
        // 判据 `< 1`：边界 1 合法（含），窗口 1 即停等形态
        assertDoesNotThrow(() -> HttpConfig.builder().bodyFeedWindow(1));
    }

    @Test
    @DisplayName("formMinSize 必须大于0")
    void formMinSizeFloor() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> HttpConfig.builder().formMinSize(0L));
        assertEquals("formMinSize must be > 0", ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> HttpConfig.builder().formMinSize(-1L));
        // 判据 `< 1`：边界 1 合法（含），与表单工厂构造器的 minSize 大于 0 校验同口径
        assertDoesNotThrow(() -> HttpConfig.builder().formMinSize(1L));
    }

    @Test
    @DisplayName("合法参数被原样承载（每个 setter 都不得吞掉入参）")
    void validValuesAreCarried() {
        HttpConfig config = HttpConfig.builder()
                .maxInFlightResponses(12)
                .showExceptionStack(true)
                .sessionCheckTime(1234L)
                .sessionMaxNotUseTime(123456L)
                .sessionCheckThreshold(9L)
                .enableHttpSchedulerLimit(true)
                .httpSchedulerLimitCount(11)
                .httpSchedulerLimitCacheThread(22)
                .httpSchedulerLimitTimeout(33L)
                .bodyFeedWindow(6)
                .formMinSize(2048L)
                .build();

        assertEquals(12, config.getMaxInFlightResponses());
        assertTrue(config.isShowExceptionStack(), "传入 true 必须覆盖默认 false");
        assertTrue(config.isEnableHttpSchedulerLimit());
        assertEquals(1234L, config.getSessionCheckTime());
        assertEquals(123456L, config.getSessionMaxNotUseTime());
        assertEquals(9L, config.getSessionCheckThreshold());
        assertEquals(11, config.getHttpSchedulerLimitCount());
        assertEquals(22, config.getHttpSchedulerLimitCacheThread());
        assertEquals(33L, config.getHttpSchedulerLimitTimeout());
        assertEquals(6, config.getBodyFeedWindow());
        assertEquals(2048L, config.getFormMinSize());
    }
}
