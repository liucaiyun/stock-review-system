package com.yan.stockreview.sim;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * DeepSeek 决策层（OpenAI 兼容接口）。
 *
 * <p><b>AI 在这里的职责被刻意收窄</b>：只允许在给定的候选池里选买哪只、买多少、卖不卖，
 * 不允许它自己报股票代码。原因是模型会「幻觉」出一个不存在的代码或一只已经退市的票，
 * 而模拟盘会老老实实按那个代码下单。给它一个封闭的候选集，这个风险就从根上消失了。
 *
 * <p>输出强制为 JSON：模型一旦自由发挥写成长篇分析，解析就会失败，而交易系统不能靠猜。
 *
 * <p>没有配置 API Key 时 {@link #available()} 返回 false，
 * 上层自动切到规则策略——功能不降级，只是少了自然语言解释。
 */
@Service
public class SimAiService {

    private static final Logger log = LoggerFactory.getLogger(SimAiService.class);

    private static final String DEFAULT_URL = "https://api.deepseek.com/chat/completions";

    @Value("${sim.ai.api-key:}")
    private String apiKey;

    @Value("${sim.ai.base-url:https://api.deepseek.com/chat/completions}")
    private String baseUrl;

    @Value("${sim.ai.model:deepseek-chat}")
    private String model;

    @Value("${sim.ai.timeout-seconds:45}")
    private int timeoutSeconds;

    private final ObjectMapper mapper;
    private final HttpClient http;

    public SimAiService(ObjectMapper mapper) {
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public boolean available() {
        return apiKey != null && !apiKey.isBlank();
    }

    public String modelName() {
        return model;
    }

    /** key 来源诊断：不暴露 key 本身，只说从哪来、长度多少，够判断配置有没有生效 */
    public String keySource() {
        if (!available()) {
            return "未配置";
        }
        String k = apiKey.trim();
        String masked = k.length() <= 8
                ? "****"
                : k.substring(0, 5) + "…" + k.substring(k.length() - 4);
        return masked + "（长度 " + k.length() + "）";
    }

    /**
     * 连通性自检：用一句最便宜的请求验证 key 是否真的可用。
     *
     * <p>为什么需要它：界面上的「AI 已接入」只表示配置里读到了 key，
     * 不代表这个 key 能过认证、有余额、能访问该模型。没有这个自检，
     * 用户会以为 AI 在工作，直到某天决策时才在日志里发现 401。
     *
     * @return 结果描述 + 是否成功
     */
    public record HealthCheck(boolean ok, String message, String detail) {}

    public HealthCheck testConnection() {
        if (!available()) {
            return new HealthCheck(false, "未配置 Key",
                    "请取消 config/secret.properties 里 sim.ai.api-key 的注释并填入真实 key，然后重启。");
        }
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("model", model);
            req.put("max_tokens", 8);
            req.put("messages", List.of(Map.of("role", "user", "content", "ping")));
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl))
                    .timeout(Duration.ofSeconds(Math.min(timeoutSeconds, 25)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(req)))
                    .build();
            HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code == 200) {
                return new HealthCheck(true, "连接正常", "模型 " + model + " 可用，Key " + keySource());
            }
            String body = resp.body() == null ? "" : abbreviate(resp.body(), 200);
            if (code == 401) {
                return new HealthCheck(false, "认证失败（401）",
                        "Key 无效或已被吊销。请到 platform.deepseek.com 确认后更新 secret.properties。");
            }
            if (code == 402) {
                return new HealthCheck(false, "余额不足（402）",
                        "账号余额为 0。请充值，否则决策会自动降级为规则模式。");
            }
            if (code == 429) {
                return new HealthCheck(false, "请求过于频繁（429）", "稍后再试，或降低决策频率。");
            }
            return new HealthCheck(false, "接口返回 HTTP " + code, body);
        } catch (java.net.http.HttpTimeoutException ex) {
            return new HealthCheck(false, "连接超时",
                    "接口 " + baseUrl + " 无响应。检查网络或代理设置。");
        } catch (Exception ex) {
            return new HealthCheck(false, "连接失败", abbreviate(ex.getMessage(), 200));
        }
    }

    /** AI 给出的原始建议 */
    public record Advice(
            String action,        // BUY / SELL / HOLD
            String code,
            Double positionPct,   // 买入时用总资产的百分之几
            String reason,
            String raw,
            boolean fromAi
    ) {
        static Advice hold(String reason) {
            return new Advice("HOLD", null, null, reason, null, false);
        }
    }

    /**
     * 请 AI 做一次决策。
     *
     * @param cash          可用现金
     * @param totalAsset    总资产
     * @param candidates    候选池（AI 只能从这里选）
     * @param positions     当前持仓
     * @param marketContext 市场环境描述
     */
    public Advice decide(double cash, double totalAsset,
                         List<Map<String, Object>> candidates,
                         List<Map<String, Object>> positions,
                         String marketContext) {
        if (!available()) {
            return Advice.hold("未配置 AI Key，改用规则策略");
        }
        try {
            String prompt = buildPrompt(cash, totalAsset, candidates, positions, marketContext);
            String body = buildRequestBody(prompt);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("AI 接口返回 {}：{}", resp.statusCode(), abbreviate(resp.body(), 300));
                return Advice.hold("AI 接口异常（HTTP " + resp.statusCode() + "），本轮不动");
            }
            String content = extractContent(resp.body());
            if (content == null || content.isBlank()) {
                return Advice.hold("AI 返回内容为空，本轮不动");
            }
            return parseAdvice(content, candidates);
        } catch (Exception ex) {
            log.warn("AI 决策失败：{}", ex.getMessage());
            return Advice.hold("AI 调用失败（" + abbreviate(ex.getMessage(), 80) + "），本轮不动");
        }
    }

    private String buildPrompt(double cash, double totalAsset,
                               List<Map<String, Object>> candidates,
                               List<Map<String, Object>> positions,
                               String marketContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是一个严格遵守纪律的 A 股模拟盘交易员。你的任务是在给定候选池中选择是否操作。\n\n");
        sb.append("## 铁律（违反即视为错误决策）\n");
        sb.append("1. 只能从下面的候选池里选股票，禁止选池外代码，禁止编造代码。\n");
        sb.append("2. 单只股票买入金额不超过总资产的 25%，总仓位不超过 80%。\n");
        sb.append("3. 没有明确机会时必须输出 HOLD。**不操作是完全正确的决策**，不要为了交易而交易。\n");
        sb.append("4. A 股 T+1：今天买入的股票明天才能卖，不要把刚买的票列为卖出对象。\n");
        sb.append("5. 手续费真实存在：买入约 0.03%（含滑点），卖出约 0.08%（含印花税）。频繁交易会被成本吃光。\n\n");

        sb.append("## 账户状态\n");
        sb.append(String.format("可用现金：%.2f 元；总资产：%.2f 元；当前仓位：%.1f%%\n\n",
                cash, totalAsset, totalAsset > 0 ? (totalAsset - cash) / totalAsset * 100 : 0));

        sb.append("## 市场环境\n").append(marketContext).append("\n\n");

        sb.append("## 当前持仓\n");
        if (positions.isEmpty()) {
            sb.append("（空仓）\n\n");
        } else {
            for (Map<String, Object> p : positions) {
                sb.append(String.format("- %s %s：%s 股，成本 %.3f，现价 %s，浮动 %s%%，距止损 %s\n",
                        p.get("code"), p.get("name"), p.get("shares"), p.get("costPrice"),
                        p.get("price"), p.get("pnlPct"), p.get("toStop")));
            }
            sb.append('\n');
        }

        sb.append("## 候选池（只能从这里选）\n");
        for (Map<String, Object> c : candidates) {
            sb.append(String.format("- %s %s | %s | 现价 %s | 评分 %s | %s\n",
                    c.get("code"), c.get("name"), c.get("industry"),
                    c.get("price"), c.get("score"), c.get("signal")));
        }
        sb.append('\n');

        sb.append("## 输出要求\n");
        sb.append("只输出一个 JSON 对象，不要任何解释文字、不要 markdown 代码块。格式：\n");
        sb.append("{\"action\":\"BUY|SELL|HOLD\",\"code\":\"6位代码或null\",");
        sb.append("\"positionPct\":数字或null,\"reason\":\"50字以内中文理由\"}\n");
        sb.append("选择 BUY 时 positionPct 表示用总资产的百分之几买入（如 15 表示 15%）。\n");
        sb.append("选择 HOLD 时 code 和 positionPct 都为 null。\n");
        return sb.toString();
    }

    private String buildRequestBody(String prompt) throws Exception {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("model", model);
        req.put("temperature", 0.2);   // 交易决策要稳定，不要创造性
        req.put("max_tokens", 500);
        req.put("stream", false);
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system",
                "content", "你是严谨的量化交易助手，只输出 JSON，不输出任何其他内容。"));
        messages.add(Map.of("role", "user", "content", prompt));
        req.put("messages", messages);
        return mapper.writeValueAsString(req);
    }

    private String extractContent(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return null;
            }
            return choices.get(0).path("message").path("content").asText(null);
        } catch (Exception ex) {
            log.debug("解析 AI 响应失败：{}", ex.getMessage());
            return null;
        }
    }

    /** 解析 AI 的 JSON，并做严格的合法性校验 */
    private Advice parseAdvice(String content, List<Map<String, Object>> candidates) {
        String json = stripCodeFence(content.trim());
        try {
            JsonNode node = mapper.readTree(json);
            String action = node.path("action").asText("HOLD").trim().toUpperCase();
            if (!action.equals("BUY") && !action.equals("SELL") && !action.equals("HOLD")) {
                return new Advice("HOLD", null, null, "AI 返回了非法动作 " + action + "，按不动处理", content, true);
            }
            if (action.equals("HOLD")) {
                return new Advice("HOLD", null, null,
                        node.path("reason").asText("AI 判定不操作"), content, true);
            }
            String rawCode = node.path("code").asText(null);
            if (rawCode == null || rawCode.isBlank() || "null".equalsIgnoreCase(rawCode)) {
                return new Advice("HOLD", null, null, "AI 选了 " + action + " 但没给代码，按不动处理", content, true);
            }
            final String code = rawCode.trim();
            // 关键校验：代码必须在候选池里
            boolean inPool = candidates.stream().anyMatch(c -> code.equals(String.valueOf(c.get("code"))));
            if (!inPool) {
                return new Advice("HOLD", null, null,
                        "AI 给出的代码 " + code + " 不在候选池内，已拦截（防止幻觉下单）", content, true);
            }
            Double pct = node.path("positionPct").isNumber() ? node.path("positionPct").asDouble() : null;
            if (pct != null) {
                // 硬性约束：单票不超过 25%
                pct = Math.max(1.0, Math.min(pct, 25.0));
            }
            String reason = node.path("reason").asText("AI 决策");
            return new Advice(action, code, pct, reason, content, true);
        } catch (Exception ex) {
            log.debug("AI 返回的 JSON 无法解析：{}", abbreviate(content, 200));
            return new Advice("HOLD", null, null, "AI 返回内容无法解析为 JSON，按不动处理", content, true);
        }
    }

    /** 去掉模型偶尔会加的 ```json 包裹 */
    private String stripCodeFence(String s) {
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) {
                s = s.substring(firstNl + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.trim();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
