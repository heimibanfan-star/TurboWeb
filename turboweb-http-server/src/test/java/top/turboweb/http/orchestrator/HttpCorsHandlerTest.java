package top.turboweb.http.orchestrator;

import org.junit.jupiter.api.Test;
import top.turboweb.http.core.message.ByteResponseMessage;
import top.turboweb.http.core.message.Headers;
import top.turboweb.http.core.message.HttpResponseMessage;
import top.turboweb.http.core.message.StatusLine;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link HttpCorsHandler} 的行为锚：按请求侧来源与预检快照写出 Fetch 规范认可的响应头——
 * 非跨域与来源不放行时整体不写、放行时回声来源并写 Vary、凭证模式下补凭证许可头；
 * 预检写允许方法、允许请求头与缓存时长（通配时回显并过滤），实际响应只写可暴露响应头；
 * 装配失败降级为不写头。
 */
class HttpCorsHandlerTest {

    /** 空正文 200 响应消息，CORS 头写入其消息头实体。 */
    private static ByteResponseMessage newResponse() {
        return new ByteResponseMessage(StatusLine.OK, new byte[0]);
    }

    /** 以给定配置建立处理器。 */
    private static HttpCorsHandler handlerWith(HttpCorsConfig config) {
        return new HttpCorsHandler(config);
    }

    @Test
    void nullConfigRejected() {
        NullPointerException e = assertThrows(NullPointerException.class, () -> new HttpCorsHandler(null));
        assertEquals("cors config must not be null", e.getMessage());
    }

    @Test
    void preflightPredicateRequiresOptionsAndRequestedMethod() {
        assertTrue(HttpCorsHandler.isPreflight("OPTIONS", "GET"));
        assertTrue(HttpCorsHandler.isPreflight("options", "GET"), "方法名比较不区分大小写");

        assertFalse(HttpCorsHandler.isPreflight("GET", "GET"), "非 OPTIONS 不是预检");
        assertFalse(HttpCorsHandler.isPreflight("OPTIONS", null), "缺 Access-Control-Request-Method 不是预检");
        assertFalse(HttpCorsHandler.isPreflight(null, "GET"), "方法名缺失不是预检");
    }

    @Test
    void nullMessageRejected() {
        HttpCorsHandler handler = handlerWith(HttpCorsConfig.builder().build());

        NullPointerException e = assertThrows(NullPointerException.class,
                () -> handler.handle("GET", "https://a.com", null, null, null));
        assertEquals("message must not be null", e.getMessage());
    }

    @Test
    void actualResponseWritesOriginExposeAndVaryOnly() {
        ByteResponseMessage response = newResponse();

        handlerWith(HttpCorsConfig.builder().build())
                .handle("GET", "https://a.com", null, null, response);

        assertEquals("https://a.com", response.headers().get("Access-Control-Allow-Origin"), "通配配置回声实际来源");
        assertEquals("Content-Disposition", response.headers().get("Access-Control-Expose-Headers"));
        assertFalse(response.headers().contains("Access-Control-Allow-Methods"), "非预检不写允许方法");
        assertFalse(response.headers().contains("Access-Control-Allow-Headers"), "非预检不写允许请求头");
        assertFalse(response.headers().contains("Access-Control-Max-Age"), "非预检不写预检缓存时长");
        assertFalse(response.headers().contains("Access-Control-Allow-Credentials"), "默认不允许携带凭证");
        assertTrue(response.headers().values("Vary").contains("Origin"), "回声实际来源必须声明 Vary: Origin");
    }

    @Test
    void absentOrEmptyOriginWritesNoCorsHeaders() {
        HttpCorsHandler handler = handlerWith(HttpCorsConfig.builder().build());

        ByteResponseMessage absent = newResponse();
        handler.handle("GET", null, null, null, absent);
        assertFalse(absent.headers().contains("Access-Control-Allow-Origin"), "无 Origin 头不是跨域请求，不写允许来源");
        assertFalse(absent.headers().contains("Vary"), "非跨域请求不写 Vary");

        ByteResponseMessage empty = newResponse();
        handler.handle("GET", "", null, null, empty);
        assertFalse(empty.headers().contains("Access-Control-Allow-Origin"), "空 Origin 头同样不写允许来源");
        assertFalse(empty.headers().contains("Vary"), "空 Origin 头不写 Vary");
    }

    @Test
    void exactOriginWhitelistAcceptsAndRejects() {
        HttpCorsHandler handler = handlerWith(HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .build());

        ByteResponseMessage allowed = newResponse();
        handler.handle("GET", "https://a.com", null, null, allowed);
        assertEquals("https://a.com", allowed.headers().get("Access-Control-Allow-Origin"), "白名单内来源回声放行");
        assertTrue(allowed.headers().values("Vary").contains("Origin"));

        ByteResponseMessage rejected = newResponse();
        handler.handle("GET", "https://evil.com", null, null, rejected);
        assertNull(rejected.headers().get("Access-Control-Allow-Origin"), "白名单外来源不写放行头");
        assertFalse(rejected.headers().contains("Vary"), "白名单外来源不写 Vary");
        assertFalse(rejected.headers().contains("Access-Control-Max-Age"), "白名单外来源任何 CORS 头都不写");
    }

    @Test
    void credentialsCombinationBranches() {
        HttpCorsConfig credentialsConfig = HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .allowCredentials(true)
                .build();

        ByteResponseMessage echoed = newResponse();
        handlerWith(credentialsConfig).handle("GET", "https://a.com", null, null, echoed);
        assertEquals("true", echoed.headers().get("Access-Control-Allow-Credentials"));
        assertEquals("https://a.com", echoed.headers().get("Access-Control-Allow-Origin"), "凭证模式下回声精确来源");
        assertEquals("Content-Disposition", echoed.headers().get("Access-Control-Expose-Headers"));
        assertTrue(echoed.headers().values("Vary").contains("Origin"));

        // 凭证开启且来源为字面星号：CORS 标准禁止组合，整体跳过不写任何头
        ByteResponseMessage star = newResponse();
        handlerWith(credentialsConfig).handle("GET", "*", null, null, star);
        assertFalse(star.headers().contains("Access-Control-Allow-Credentials"), "凭证与字面星号组合整体跳过");
        assertNull(star.headers().get("Access-Control-Allow-Origin"));
        assertFalse(star.headers().contains("Vary"));

        ByteResponseMessage denied = newResponse();
        handlerWith(credentialsConfig).handle("GET", "https://evil.com", null, null, denied);
        assertFalse(denied.headers().contains("Access-Control-Allow-Credentials"), "来源未过放行门不写凭证头");
        assertNull(denied.headers().get("Access-Control-Allow-Origin"), "来源未过放行门不写放行头");
        assertFalse(denied.headers().contains("Vary"));
    }

    @Test
    void preflightWithWildcardListsEchoesRequestValues() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of("*"))
                .allowedHeaders(List.of("*"))
                .maxAge(600)
                .build();
        ByteResponseMessage response = newResponse();

        handlerWith(config).handle("OPTIONS", "https://a.com", "PATCH", "Authorization, X-Token", response);

        assertEquals("https://a.com", response.headers().get("Access-Control-Allow-Origin"));
        assertEquals("PATCH", response.headers().get("Access-Control-Allow-Methods"), "通配方法回显预检请求的方法");
        assertEquals("Authorization,X-Token", response.headers().get("Access-Control-Allow-Headers"),
                "通配请求头回显预检请求的头列表并归一空白");
        assertEquals("600", response.headers().get("Access-Control-Max-Age"), "maxAge 数值转串");
        assertFalse(response.headers().contains("Access-Control-Expose-Headers"), "预检不写可暴露响应头");
        List<String> vary = response.headers().values("Vary");
        assertTrue(vary.contains("Origin"));
        assertTrue(vary.contains("Access-Control-Request-Method"));
        assertTrue(vary.contains("Access-Control-Request-Headers"));
    }

    @Test
    void preflightWithExplicitListsWritesConfiguredValues() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of("GET", "PUT"))
                .allowedHeaders(List.of("X-Token", "Content-Type"))
                .maxAge(600)
                .build();
        ByteResponseMessage response = newResponse();

        handlerWith(config).handle("OPTIONS", "https://a.com", "GET", "X-Token", response);

        assertEquals("GET,PUT", response.headers().get("Access-Control-Allow-Methods"), "显式方法列表逗号 join");
        assertEquals("X-Token,Content-Type", response.headers().get("Access-Control-Allow-Headers"),
                "显式请求头列表逗号 join");
        assertEquals("600", response.headers().get("Access-Control-Max-Age"));
    }

    @Test
    void preflightWithCredentialsEchoesAuthorization() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedOrigins(List.of("https://a.com"))
                .allowedMethods(List.of("*"))
                .allowedHeaders(List.of("*"))
                .allowCredentials(true)
                .build();
        ByteResponseMessage response = newResponse();

        handlerWith(config).handle("OPTIONS", "https://a.com", "GET", "authorization", response);

        assertEquals("true", response.headers().get("Access-Control-Allow-Credentials"));
        assertEquals("authorization", response.headers().get("Access-Control-Allow-Headers"),
                "凭证模式下 Authorization 必须显式出现在允许列表");
    }

    @Test
    void preflightEchoFiltersInvalidTokensAndWildcard() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of("*"))
                .allowedHeaders(List.of("*"))
                .build();
        HttpCorsHandler handler = handlerWith(config);

        ByteResponseMessage filtered = newResponse();
        handler.handle("OPTIONS", "https://a.com", "GE T", "X-A, *, Bad Header, X-A", filtered);
        assertFalse(filtered.headers().contains("Access-Control-Allow-Methods"), "非法方法不回显");
        assertEquals("X-A", filtered.headers().get("Access-Control-Allow-Headers"),
                "非法 token 与字面星号被丢弃，重复项去重");
        assertEquals("3600", filtered.headers().get("Access-Control-Max-Age"), "预检缓存时长照常写出");

        ByteResponseMessage star = newResponse();
        handler.handle("OPTIONS", "https://a.com", "*", "*", star);
        assertFalse(star.headers().contains("Access-Control-Allow-Methods"), "字面星号方法不回显");
        assertFalse(star.headers().contains("Access-Control-Allow-Headers"), "字面星号请求头不回显");
    }

    @Test
    void preflightWithoutRequestedHeadersOmitsAllowHeaders() {
        ByteResponseMessage response = newResponse();

        handlerWith(HttpCorsConfig.builder().build())
                .handle("OPTIONS", "https://a.com", "GET", null, response);

        assertEquals("GET,POST,PUT,DELETE", response.headers().get("Access-Control-Allow-Methods"),
                "默认方法为显式列表");
        assertFalse(response.headers().contains("Access-Control-Allow-Headers"),
                "预检未请求自定义头时不写允许请求头");
    }

    @Test
    void nonPreflightRequestWithRequestHeadersTreatedAsActualResponse() {
        ByteResponseMessage response = newResponse();

        handlerWith(HttpCorsConfig.builder().build())
                .handle("GET", "https://a.com", "GET", "X-Token", response);

        assertEquals("Content-Disposition", response.headers().get("Access-Control-Expose-Headers"));
        assertFalse(response.headers().contains("Access-Control-Allow-Methods"), "非 OPTIONS 不按预检处理");
        assertFalse(response.headers().contains("Access-Control-Allow-Headers"));
        assertFalse(response.headers().contains("Access-Control-Max-Age"));
    }

    @Test
    void emptyExplicitListsOmitCorrespondingHeaders() {
        HttpCorsConfig config = HttpCorsConfig.builder()
                .allowedMethods(List.of())
                .allowedHeaders(List.of())
                .exposedHeaders(List.of())
                .build();
        HttpCorsHandler handler = handlerWith(config);

        ByteResponseMessage preflight = newResponse();
        handler.handle("OPTIONS", "https://a.com", "GET", "X-Token", preflight);
        assertFalse(preflight.headers().contains("Access-Control-Allow-Methods"), "空方法列表不写该头");
        assertFalse(preflight.headers().contains("Access-Control-Allow-Headers"), "空请求头列表不写该头");
        assertEquals("3600", preflight.headers().get("Access-Control-Max-Age"));

        ByteResponseMessage actual = newResponse();
        handler.handle("GET", "https://a.com", null, null, actual);
        assertFalse(actual.headers().contains("Access-Control-Expose-Headers"), "空暴露头列表不写该头");
    }

    @Test
    void wildcardExposeHeadersWrittenWhenCredentialsOff() {
        ByteResponseMessage response = newResponse();

        handlerWith(HttpCorsConfig.builder().exposedHeaders(List.of("*")).build())
                .handle("GET", "https://a.com", null, null, response);

        assertEquals("*", response.headers().get("Access-Control-Expose-Headers"),
                "未开启凭证时暴露头通配合法");
    }

    @Test
    void zeroMaxAgeWrittenOnPreflight() {
        ByteResponseMessage response = newResponse();

        handlerWith(HttpCorsConfig.builder().maxAge(0).build())
                .handle("OPTIONS", "https://a.com", "GET", null, response);

        assertEquals("0", response.headers().get("Access-Control-Max-Age"), "0 秒合法，表示不缓存");
    }

    @Test
    void wildcardOriginValueEchoedWhenCredentialsOff() {
        ByteResponseMessage response = newResponse();

        handlerWith(HttpCorsConfig.builder().build())
                .handle("GET", "*", null, null, response);

        assertEquals("*", response.headers().get("Access-Control-Allow-Origin"),
                "未开启凭证时字面星号来源按普通来源回声");
        assertEquals("Content-Disposition", response.headers().get("Access-Control-Expose-Headers"));
        assertFalse(response.headers().contains("Access-Control-Allow-Credentials"));
    }

    @Test
    void assemblyFailureDegradesWithoutThrowing() {
        FailingHeadersMessage message = new FailingHeadersMessage();

        assertDoesNotThrow(() -> handlerWith(HttpCorsConfig.builder().build())
                .handle("GET", "https://a.com", null, null, message), "CORS 头装配失败不得逃出处理器");

        assertNull(message.headers().get("Access-Control-Allow-Origin"), "装配失败的响应按无 CORS 头降级");
        assertFalse(message.headers().contains("Vary"), "装配失败不留下部分 CORS 头");
    }

    /** 首次读头即抛错、其后恢复正常的响应消息：钉住装配失败只降级不外抛。 */
    private static final class FailingHeadersMessage extends HttpResponseMessage<String> {

        private final AtomicInteger headerCalls = new AtomicInteger();

        FailingHeadersMessage() {
            super(StatusLine.OK, "body");
        }

        @Override
        public Headers headers() {
            if (headerCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("cors assembly failure");
            }
            return super.headers();
        }
    }
}