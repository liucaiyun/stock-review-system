package com.yan.stockreview.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 锁住「状态码不能撒谎」这条规则。
 *
 * <p>回归背景：曾经所有异常都走 {@code @ExceptionHandler(Exception.class)}，
 * 于是访问不存在的路径（含浏览器自动请求的 /favicon.ico）返回 <b>500</b> 并被记成 ERROR。
 * 这类问题的危害是隐性的——日志里 100% 的 ERROR 都是假警报，真出故障时反而没人看。
 */
class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void missingResourceIs404NotServerError() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/favicon.ico");
        NoResourceFoundException ex = new NoResourceFoundException(
                org.springframework.http.HttpMethod.GET, "/favicon.ico");

        ResponseEntity<java.util.Map<String, String>> res = handler.notFound(ex, req);

        assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode(),
                "路径不存在必须是 404；报 500 会让监控误判成服务故障");
        assertEquals(404, res.getStatusCode().value());
    }

    @Test
    void noHandlerFoundIsAlso404() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/nope");
        NoHandlerFoundException ex = new NoHandlerFoundException("GET", "/api/nope", null);

        assertEquals(HttpStatus.NOT_FOUND, handler.notFound(ex, req).getStatusCode());
    }

    @Test
    void badParameterIs400() {
        ResponseEntity<java.util.Map<String, String>> res =
                handler.badRequest(new IllegalArgumentException("纪律线幅度需在 0.5 ~ 90 之间"));
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertEquals("纪律线幅度需在 0.5 ~ 90 之间", res.getBody().get("message"));
    }

    @Test
    void businessConflictIs409ButUpstreamIs502() {
        // 用户可修正的冲突 → 409
        assertEquals(HttpStatus.CONFLICT,
                handler.upstream(new IllegalStateException("600519 已在自选中")).getStatusCode());
        // 行情源挂了 → 502，不是 500
        assertEquals(HttpStatus.BAD_GATEWAY,
                handler.upstream(new IllegalStateException("拉取K线失败：超时")).getStatusCode());
    }

    @Test
    void unexpectedExceptionIsStill500() {
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR,
                handler.other(new RuntimeException("真的没预料到")).getStatusCode(),
                "真正的未知异常必须保留 500，不能被前面的规则吞掉");
    }

    @Test
    void missingRequestBodyIs400NotServerError() {
        // 漏传 body / Content-Type 写错 / JSON 不合法 → 都是调用方问题，应 400
        Exception ex = new org.springframework.http.converter.HttpMessageNotReadableException(
                "Required request body is missing", (org.springframework.http.HttpInputMessage) null);
        assertEquals(HttpStatus.BAD_REQUEST, handler.badRequestDetail(ex).getStatusCode());
    }

    @Test
    void missingRequestParameterIs400() {
        Exception ex = new org.springframework.web.bind.MissingServletRequestParameterException(
                "token", "String");
        assertEquals(HttpStatus.BAD_REQUEST, handler.badRequestDetail(ex).getStatusCode());
    }

    @Test
    void clientAbortIsNotTreatedAsServerFault() {
        // 客户端断连会被包好几层，异常链里才看得到原因
        Exception wrapped = new RuntimeException("ServletOutputStream failed to flush",
                new java.io.IOException("Connection reset by peer"));
        ResponseEntity<java.util.Map<String, String>> res = handler.other(wrapped);

        // 不再带 message body：连接已经断了，写回去也没人收
        assertEquals(null, res.getBody(), "客户端断开时不应再尝试写响应体");
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
    }
}
