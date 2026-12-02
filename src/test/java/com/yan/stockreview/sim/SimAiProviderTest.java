package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * AI 供应商识别与配置一致性检查。
 *
 * <p>防的是这个真实场景：把 base-url 换成火山方舟，却忘了改 model（还留着 deepseek-chat）。
 * 请求会返回 404 / model not found，错误信息是上游给的，很难一眼看出是配置不匹配。
 * {@code configWarning()} 就是为了在界面上提前把这个矛盾指出来。
 */
class SimAiProviderTest {

    private static SimAiService service(String baseUrl, String model) {
        SimAiService s = new SimAiService(new com.fasterxml.jackson.databind.ObjectMapper());
        ReflectionTestUtils.setField(s, "apiKey", "test-key");
        ReflectionTestUtils.setField(s, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(s, "model", model);
        return s;
    }

    @Test
    void detectsDeepSeek() {
        var s = service("https://api.deepseek.com/chat/completions", "deepseek-chat");
        assertEquals(SimAiService.Provider.DEEPSEEK, s.provider());
        assertEquals("DeepSeek", s.providerLabel());
        assertNull(s.configWarning(), "url 和 model 匹配时不该有警告");
    }

    @Test
    void detectsVolcengineArk() {
        var s = service("https://ark.cn-beijing.volces.com/api/v3/chat/completions",
                "doubao-seed-2-1-pro-260915");
        assertEquals(SimAiService.Provider.ARK, s.provider());
        assertEquals("火山方舟", s.providerLabel());
        assertNull(s.configWarning(), "火山 url + 豆包模型应视为正常");
    }

    @Test
    void detectsArkEndpointId() {
        // 用推理接入点 ID 也是常态
        var s = service("https://ark.cn-beijing.volces.com/api/v3/chat/completions", "ep-20241126-abc");
        assertEquals(SimAiService.Provider.ARK, s.provider());
        assertNull(s.configWarning(), "接入点 ID 不该被当成配置错误");
    }

    @Test
    void arkHostsThirdPartyModelsWithoutWarning() {
        // 方舟托管了 deepseek 系列（如 deepseek-v4-1-flash-261017），这是正常配置。
        // 早期版本用「方舟 + 非 doubao = 错」判断，会把这个完全可用的配置误报成错误。
        var s = service("https://ark.cn-beijing.volces.com/api/v3/chat/completions",
                "deepseek-v4-1-flash-261017");
        assertNull(s.configWarning(), "方舟托管的 deepseek 模型不该报配置警告");

        var kimi = service("https://ark.cn-beijing.volces.com/api/v3/chat/completions", "kimi-k2-250905");
        assertNull(kimi.configWarning());
    }

    @Test
    void warnsWhenArkUrlWithUnknownModel() {
        // 真正该拦的：方舟地址配了一个两边都不认识的模型名
        var s = service("https://ark.cn-beijing.volces.com/api/v3/chat/completions", "gpt-4o");
        assertNotNull(s.configWarning(), "方舟地址配 OpenAI 模型名应提示核对");
        assertTrue(s.configWarning().contains("gpt-4o"), "警告应点出问题模型名");
    }

    @Test
    void unknownProviderForCustomProxy() {
        var s = service("https://my-proxy.example.com/v1/chat/completions", "some-model");
        assertEquals(SimAiService.Provider.UNKNOWN, s.provider());
        assertEquals("自定义中转", s.providerLabel());
    }

    @Test
    void notConfiguredHasNoWarning() {
        var s = new SimAiService(new com.fasterxml.jackson.databind.ObjectMapper());
        ReflectionTestUtils.setField(s, "apiKey", "");
        ReflectionTestUtils.setField(s, "baseUrl", "https://ark.cn-beijing.volces.com/api/v3/chat/completions");
        ReflectionTestUtils.setField(s, "model", "deepseek-chat");
        assertNull(s.configWarning(), "没配 key 时不该刷配置警告，否则纯噪音");
    }
}
