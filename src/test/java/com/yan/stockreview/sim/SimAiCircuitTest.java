package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * AI 调用熔断行为。
 *
 * <p>用本地真实 HTTP 服务（不是 mock HttpClient）验证三件事：
 * <ol>
 *   <li>连续失败达到阈值后熔断打开，期间不再向上游发请求；</li>
 *   <li>熔断期的 HOLD 是 fromAi=false —— 走规则兜底，绝不能被当成
 *       「AI 覆盖规则信号」而压制买入；</li>
 *   <li>成功一次后失败计数重置。</li>
 * </ol>
 */
class SimAiCircuitTest {

    private HttpServer server;
    private AtomicInteger hits;
    private SimAiService service;

    @BeforeEach
    void setUp() throws Exception {
        hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", ex -> {
            hits.incrementAndGet();
            byte[] body = "{\"error\":\"boom\"}".getBytes();
            ex.sendResponseHeaders(500, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();

        service = new SimAiService(new ObjectMapper());
        ReflectionTestUtils.setField(service, "apiKey", "test-key");
        ReflectionTestUtils.setField(service, "baseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
        ReflectionTestUtils.setField(service, "model", "test-model");
        ReflectionTestUtils.setField(service, "timeoutSeconds", 10);
        ReflectionTestUtils.setField(service, "circuitFailThreshold", 3);
        ReflectionTestUtils.setField(service, "circuitOpenSeconds", 600);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void circuitOpensAfterConsecutiveFailuresAndStopsHittingUpstream() {
        // 前 3 次：每次都真实打到上游（都失败）
        for (int i = 0; i < 3; i++) {
            service.decide(100000, 100000, List.of(), List.of(), "ctx");
        }
        assertEquals(3, hits.get(), "熔断前每次决策都应真实调用上游");

        // 第 4 次：熔断已打开，不应再发请求
        SimAiService.Advice advice = service.decide(100000, 100000, List.of(), List.of(), "ctx");
        assertEquals(3, hits.get(), "熔断期不得再向上游发请求");
        assertFalse(advice.fromAi(), "熔断期的 HOLD 必须 fromAi=false，走规则兜底而非 AI 否决");
        assertTrue(advice.reason().contains("熔断"), "拒绝原因应说明是熔断：" + advice.reason());
    }

    @Test
    void successResetsFailureCount() throws Exception {
        // 先失败 2 次（不到阈值）
        service.decide(100000, 100000, List.of(), List.of(), "ctx");
        service.decide(100000, 100000, List.of(), List.of(), "ctx");

        // 换成成功响应：再来 2 次失败也不会熔断（计数已被成功重置）
        server.removeContext("/chat/completions");
        server.createContext("/chat/completions", ex -> {
            hits.incrementAndGet();
            byte[] body = ("{\"choices\":[{\"message\":{\"content\":\""
                    + "{\\\"action\\\":\\\"HOLD\\\",\\\"reason\\\":\\\"稳\\\"}\"}}]}").getBytes();
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        SimAiService.Advice ok = service.decide(100000, 100000, List.of(), List.of(), "ctx");
        assertTrue(ok.fromAi(), "成功响应应被正常解析为 AI 决策");

        // 成功后再失败 2 次（阈值 3）：不应熔断
        server.removeContext("/chat/completions");
        server.createContext("/chat/completions", ex -> {
            hits.incrementAndGet();
            byte[] body = "err".getBytes();
            ex.sendResponseHeaders(500, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        service.decide(100000, 100000, List.of(), List.of(), "ctx");
        service.decide(100000, 100000, List.of(), List.of(), "ctx");
        assertEquals(5, hits.get(), "重置后 2 次失败不应触发熔断（阈值 3）");
    }
}
