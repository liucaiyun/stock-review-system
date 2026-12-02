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
 * AI 决策层（OpenAI 兼容接口）。
 *
 * <p><b>支持多个供应商，靠 base-url 自动识别</b>：DeepSeek 与火山方舟（豆包）
 * 都兼容 OpenAI 的 {@code /chat/completions} 协议，请求/响应结构完全一致，
 * 所以不需要为每家写一套适配——只换 base-url、model、key 三样即可。
 * 界面上会显示识别出的供应商名，避免「配了火山却以为在用 DeepSeek」。
 *
 * <table border="1">
 *   <tr><th>供应商</th><th>base-url</th><th>model 示例</th></tr>
 *   <tr><td>DeepSeek</td><td>https://api.deepseek.com/chat/completions</td><td>deepseek-chat</td></tr>
 *   <tr><td>火山方舟</td><td>https://ark.cn-beijing.volces.com/api/v3/chat/completions</td>
 *       <td>doubao-seed-2-1-pro-260915 或接入点 ID ep-xxxx</td></tr>
 * </table>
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

    /** 供应商类型，用于展示与错误提示措辞 */
    public enum Provider {
        DEEPSEEK("DeepSeek", "platform.deepseek.com"),
        ARK("火山方舟", "console.volcengine.com/ark"),
        OPENAI("OpenAI", "platform.openai.com"),
        UNKNOWN("自定义中转", "");

        private final String label;
        private final String console;

        Provider(String label, String console) {
            this.label = label;
            this.console = console;
        }

        public String label() {
            return label;
        }

        /** 控制台地址，用于「去这里确认 key」的提示 */
        public String console() {
            return console;
        }
    }

    @Value("${sim.ai.api-key:}")
    private String apiKey;

    @Value("${sim.ai.base-url:https://api.deepseek.com/chat/completions}")
    private String baseUrl;

    @Value("${sim.ai.model:deepseek-chat}")
    private String model;

    @Value("${sim.ai.timeout-seconds:45}")
    private int timeoutSeconds;

    /**
     * 是否关闭深度思考（仅对火山方舟的 reasoning 模型生效）。
     *
     * <p>默认 true：交易决策要的是稳定快速，不是推理过程。
     * 如果你用的模型不支持该参数、或想看看它的思考过程，可以设成 false。
     */
    @Value("${sim.ai.thinking-disabled:true}")
    private boolean thinkingDisabled;

    /**
     * 单次响应的最大 token。默认 800。
     *
     * <p>原来是硬编码 500。对普通对话模型够了，但 reasoning 模型会先烧推理 token——
     * 实测「关掉思考」后 11 tokens 就够，但万一用户开了思考，500 可能全被推理吃掉，
     * 导致正文为空。给到 800 留余量，同时仍能防止跑飞。
     */
    @Value("${sim.ai.max-tokens:800}")
    private int maxTokens;

    /**
     * 熔断阈值：连续失败多少次后暂停调用。默认 3。
     *
     * <p>上游限流（429）或网络故障时，如果不熔断，每一轮决策都要白等一个完整超时
     * （45 秒）才降级规则——一天 10 轮就是数分钟纯浪费。熔断期间 decide 立即返回
     * fromAi=false 的 HOLD，走规则兜底；成功一次即重置计数。
     */
    @Value("${sim.ai.circuit-fail-threshold:3}")
    private int circuitFailThreshold;

    /** 熔断持续时间（秒）。默认 300（5 分钟）。 */
    @Value("${sim.ai.circuit-open-seconds:300}")
    private int circuitOpenSeconds;

    private final Object circuitLock = new Object();
    private int consecutiveFailures = 0;
    private long circuitOpenUntilMillis = 0;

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

    /** 根据 base-url 识别供应商。用户可能只改了 url 忘了改 model，这里能提前暴露。 */
    public Provider provider() {
        if (baseUrl == null) {
            return Provider.UNKNOWN;
        }
        String u = baseUrl.toLowerCase();
        if (u.contains("deepseek.com")) {
            return Provider.DEEPSEEK;
        }
        if (u.contains("volces.com") || u.contains("volcengine")) {
            return Provider.ARK;
        }
        if (u.contains("openai.com")) {
            return Provider.OPENAI;
        }
        return Provider.UNKNOWN;
    }

    /** 展示用的供应商描述，例如「火山方舟」 */
    public String providerLabel() {
        return provider().label();
    }

    /**
     * 配置一致性检查。
     *
     * <p><b>唯一要判断的真实错误</b>：把 DeepSeek 官方地址和方舟专用模型名混搭，
     * 或反之——这种组合一定调不通，而且报错来自上游，很难一眼看出是配置不匹配。
     *
     * <p><b>不能误判的情况</b>：火山方舟除了自家的 doubao 系列，也托管了 deepseek、
     * kimi 等第三方模型（如 {@code deepseek-v4-1-flash-261017}）。
     * 早期版本用「方舟 + 非 doubao = 错」判断，会把完全正常的配置报成错误，
     * 反而让人去改本来正确的值。
     *
     * @return 警告文案；没问题时返回 null
     */
    public String configWarning() {
        if (!available()) {
            return null;
        }
        Provider p = provider();
        String m = model == null ? "" : model.toLowerCase();

        // 只在「明确走方舟官方地址」时才检查，避免把自定义中转也误判
        if (p != Provider.ARK) {
            return null;
        }
        // 方舟托管的第三方模型白名单：这些出现在方舟上是正常的
        boolean hostedOnArk = m.startsWith("doubao") || m.startsWith("deepseek")
                || m.startsWith("kimi") || m.startsWith("ep-")
                || m.startsWith("moonshot") || m.startsWith("glm");
        if (!hostedOnArk) {
            return "base-url 指向火山方舟，但 model 是 " + model
                    + "。方舟的模型 ID 通常以 doubao / deepseek / kimi 开头，"
                    + "或形如 ep-xxxx 的接入点。请到控制台模型列表核对。";
        }
        return null;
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
                    "请在 config/secret.properties 里设置 sim.ai.api-key，然后重启。");
        }
        Provider p = provider();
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
                String warn = configWarning();
                return new HealthCheck(true, "连接正常",
                        p.label() + " · 模型 " + model + " 可用，Key " + keySource()
                                + (warn == null ? "" : "。注意：" + warn));
            }
            String body = resp.body() == null ? "" : abbreviate(resp.body(), 200);
            if (code == 401 || code == 403) {
                return new HealthCheck(false, "认证失败（" + code + "）",
                        p.label() + " 拒绝了该 Key。请到 " + p.console() + " 确认 Key 有效且有该模型权限。");
            }
            if (code == 402) {
                return new HealthCheck(false, "余额不足（402）",
                        p.label() + " 账号余额或配额不足。请充值，否则决策会自动降级为规则模式。");
            }
            if (code == 404) {
                // 404 在两家云上最常见的原因是「模型名不存在」或「模型未开通」，而不是路径写错
                String warn = configWarning();
                return new HealthCheck(false, "模型或路径不存在（404）",
                        (warn != null ? warn + " " : "")
                                + "当前 base-url=" + baseUrl + "，model=" + model
                                + "。请核对该 " + p.label() + " 账号是否已开通此模型，"
                                + "或把 model 换成接入点 ID（形如 ep-xxxx）。");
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
        // 熔断检查：连续失败期间不再调用上游，立即降级规则策略（fromAi=false），
        // 不让每一轮决策都白等超时
        synchronized (circuitLock) {
            if (System.currentTimeMillis() < circuitOpenUntilMillis) {
                return Advice.hold("AI 熔断中（连续失败 " + consecutiveFailures + " 次，"
                        + "暂停调用 " + circuitOpenSeconds + " 秒），本轮走规则策略");
            }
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
                recordFailure();
                log.warn("AI 接口返回 {}：{}", resp.statusCode(), abbreviate(resp.body(), 300));
                return Advice.hold("AI 接口异常（HTTP " + resp.statusCode() + "），本轮不动");
            }
            String content = extractContent(resp.body());
            if (content == null || content.isBlank()) {
                recordFailure();
                return Advice.hold("AI 返回内容为空，本轮不动");
            }
            recordSuccess();
            return parseAdvice(content, candidates);
        } catch (Exception ex) {
            recordFailure();
            log.warn("AI 决策失败：{}", ex.getMessage());
            return Advice.hold("AI 调用失败（" + abbreviate(ex.getMessage(), 80) + "），本轮不动");
        }
    }

    private void recordFailure() {
        synchronized (circuitLock) {
            consecutiveFailures++;
            if (consecutiveFailures >= Math.max(1, circuitFailThreshold)
                    && System.currentTimeMillis() >= circuitOpenUntilMillis) {
                circuitOpenUntilMillis = System.currentTimeMillis()
                        + Math.max(10, circuitOpenSeconds) * 1000L;
                log.warn("AI 连续失败 {} 次，熔断 {} 秒，期间自动降级为规则策略",
                        consecutiveFailures, circuitOpenSeconds);
            }
        }
    }

    private void recordSuccess() {
        synchronized (circuitLock) {
            consecutiveFailures = 0;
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

    /**
     * 构造请求体。
     *
     * <p><b>为什么这里要区分供应商</b>：
     * 火山方舟的 deepseek 系列（如 deepseek-v4-1-flash）是 <b>reasoning 模型</b>，
     * 默认会先生成一大段推理过程再给答案。实测对比（同一提示词）：
     * <pre>
     *   默认（开思考）： completion=69 tokens，其中 reasoning=57，耗时 1.1s
     *   thinking=disabled：completion=11 tokens，reasoning=0，耗时 1.0s
     * </pre>
     * 交易决策要的是「按固定规则快速给结论」，不是推理过程——
     * 关掉思考既省 84% token，也避免 reasoning 内容干扰 JSON 解析。
     *
     * <p>DeepSeek 官方接口不认 {@code thinking} 字段，传了会报错，所以只在方舟下加。
     */
    private String buildRequestBody(String prompt) throws Exception {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("model", model);
        req.put("temperature", 0.2);   // 交易决策要稳定，不要创造性
        req.put("max_tokens", maxTokens);
        req.put("stream", false);

        // 火山方舟：关掉深度思考。reasoning 模型不关会白烧 token 且拖慢决策。
        if (provider() == Provider.ARK && thinkingDisabled) {
            req.put("thinking", Map.of("type", "disabled"));
        }

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system",
                "content", "你是严谨的量化交易助手，只输出 JSON，不输出任何其他内容。"));
        messages.add(Map.of("role", "user", "content", prompt));
        req.put("messages", messages);
        return mapper.writeValueAsString(req);
    }

    /**
     * 从响应里取正文。
     *
     * <p><b>reasoning 模型的陷阱</b>：方舟的 deepseek 系列会在 message 里多一个
     * {@code reasoning_content}（推理过程）。如果 max_tokens 太小，推理会把额度烧完，
     * 导致 {@code content} 为空——表现是「AI 返回内容为空，本轮不动」，很难判断原因。
     * 这里在 content 为空时把 reasoning 的尾部带进日志，便于定位。
     */
    private String extractContent(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                log.warn("AI 响应里没有 choices：{}", abbreviate(body, 200));
                return null;
            }
            JsonNode message = choices.get(0).path("message");
            String content = message.path("content").asText(null);
            if (content == null || content.isBlank()) {
                String reasoning = message.path("reasoning_content").asText("");
                JsonNode usage = root.path("usage");
                int reasoningTokens = usage.path("completion_tokens_details")
                        .path("reasoning_tokens").asInt(0);
                if (reasoningTokens > 0) {
                    log.warn("AI 正文为空，但已消耗 {} 个推理 token（max_tokens={} 可能不够）。"
                                    + "建议提高 sim.ai.max-tokens 或确认 sim.ai.thinking-disabled=true。"
                                    + "推理尾部：{}",
                            reasoningTokens, maxTokens, abbreviate(reasoning, 150));
                }
            }
            return content;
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
