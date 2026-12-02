package com.yan.stockreview.config;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 统一异常出口。核心原则：<b>区分「客户端请求错了」和「服务器坏了」</b>。
 *
 * <p>为什么要有这一层：以前只有一个 {@code @ExceptionHandler(Exception.class)} 兜底，
 * 于是「访问 /favicon.ico 不存在」这种再正常不过的请求，也被记成
 * {@code ERROR 未处理异常} 并返回 <b>500</b>。后果有两层：
 * <ol>
 *   <li><b>日志被污染</b>——真正需要关注的错误混在一堆假的 ERROR 里，看日志的人会逐渐不看了；</li>
 *   <li><b>状态码说谎</b>——404 被报成 500，任何基于状态码的监控/告警都会误判成服务故障。</li>
 * </ol>
 *
 * <p>现在的分流：
 * <table border="1">
 *   <tr><th>异常</th><th>状态码</th><th>日志级别</th><th>含义</th></tr>
 *   <tr><td>NoResourceFoundException / NoHandlerFoundException</td><td>404</td><td>DEBUG</td><td>路径不存在（含 favicon、扫描器探测）</td></tr>
 *   <tr><td>IllegalArgumentException</td><td>400</td><td>WARN</td><td>参数不合法，用户可改</td></tr>
 *   <tr><td>IllegalStateException（业务冲突）</td><td>409</td><td>WARN</td><td>状态冲突，用户可改</td></tr>
 *   <tr><td>IllegalStateException（其余）</td><td>502</td><td>WARN</td><td>上游行情/网络问题</td></tr>
 *   <tr><td>Exception</td><td>500</td><td>ERROR + 堆栈</td><td>真的没预料到，需要人看</td></tr>
 * </table>
 *
 * <p>静态资源放行见 {@link WebConfig}：{@code /favicon.ico} 不再走这个处理器，直接返回图标或 204。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * 访问不存在的路径 → 404，且只记 DEBUG。
     *
     * <p>这类请求绝大多数是：浏览器自动要 favicon、爬虫/扫描器探测、手敲错地址。
     * 都不该产生 WARN 以上的日志——记了也没人能处理。
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, String>> notFound(Exception ex, HttpServletRequest request) {
        String path = request == null ? null : request.getRequestURI();
        log.debug("路径不存在（404）：{}", path);
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("message", "没有这个路径：" + (path == null ? "" : path)));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException ex) {
        String msg = ex.getMessage() == null ? "参数错误" : ex.getMessage();
        log.warn("请求参数错误：{}", msg);
        return ResponseEntity.badRequest().body(Map.of("message", msg));
    }

    /**
     * 请求体缺失或格式不对 → 400，不是 500。
     *
     * <p>这类错误百分之百是调用方的问题（漏传 body、Content-Type 写错、JSON 不合法），
     * 记成 ERROR 会让日志里的人以为自己写错了服务端代码。
     */
    @ExceptionHandler({
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.bind.MissingRequestHeaderException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.web.bind.MethodArgumentNotValidException.class
    })
    public ResponseEntity<Map<String, String>> badRequestDetail(Exception ex) {
        String msg = ex.getMessage() == null ? "请求格式不正确" : ex.getMessage();
        log.warn("请求格式错误：{}", msg);
        return ResponseEntity.badRequest().body(Map.of("message", msg));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> upstream(IllegalStateException ex) {
        String msg = ex.getMessage() == null ? "操作失败" : ex.getMessage();
        if (isBusinessConflict(msg)) {
            log.warn("业务冲突：{}", msg);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", msg));
        }
        // 其余 IllegalStateException 多为上游行情/网络问题，按网关错误返回，同时留日志（之前完全静默）
        log.warn("上游/状态异常：{}", msg, ex);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", msg));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> other(Exception ex) {
        String msg = ex.getMessage() == null ? "服务器错误" : ex.getMessage();

        // 客户端主动断开（刷新页面、切走、curl 超时）会让写响应时报 Connection reset / Broken pipe。
        // 这不是服务端故障，也不该返回状态码（连接已经没了），记 DEBUG 即可。
        if (isClientAbort(ex)) {
            log.debug("客户端提前断开连接：{}", msg);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }

        log.error("未处理异常：{}", msg, ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("message", msg));
    }

    /**
     * 判断是不是「客户端先挂了」。
     *
     * <p>Spring 会把 IO 异常包成 ServletException，异常链里才藏得住原因，
     * 所以这里要顺着 cause 往下找，不能只看最外层类型。
     */
    private static boolean isClientAbort(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            String text = (cur.getClass().getSimpleName() + " " + cur.getMessage()).toLowerCase();
            if (text.contains("connection reset") || text.contains("broken pipe")
                    || text.contains("connection abort") || text.contains("clientabort")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 这些是「用户可修正」的业务冲突，应返回 409 而不是 502。 */
    private static boolean isBusinessConflict(String msg) {
        return msg.contains("已在自选") || msg.contains("已有持仓") || msg.contains("超过上限")
                || msg.contains("已处理") || msg.contains("不存在") || msg.contains("请填写");
    }
}
