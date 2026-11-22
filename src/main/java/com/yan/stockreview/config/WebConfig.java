package com.yan.stockreview.config;

import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 根级杂项请求。
 *
 * <p>为什么需要它：浏览器（以及各种扫描器）会无条件请求 {@code /favicon.ico}，
 * 而项目的图标是 {@code static/favicon.svg}。以前那个请求落进
 * {@link ApiExceptionHandler} 的兜底分支，被记成 ERROR 并返回 <b>500</b>——
 * 等于把「本来就没问题的事」写成「服务器故障」，日志和状态码一起被污染。
 *
 * <p>处理方式：{@code /favicon.ico} 用 302 指向真正的 svg 图标。浏览器会缓存这次跳转，
 * 之后基本不再产生请求。注意这里**只有一条**到 {@code /favicon.ico} 的映射——
 * 同一路径注册两个处理方法会直接启动失败（Ambiguous mapping）。
 */
@RestController
public class WebConfig {

    /** 浏览器默认请求 .ico，重定向到真实图标。 */
    @GetMapping("/favicon.ico")
    public ResponseEntity<Void> favicon() {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create("/favicon.svg"))
                .build();
    }

    /** 扫描器常用路径，静默返回 204，不写日志。 */
    @GetMapping({"/robots.txt", "/sitemap.xml"})
    public ResponseEntity<Void> quietProbe() {
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }
}
