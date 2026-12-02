package com.yan.stockreview.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.yan.stockreview.dto.QuoteSnapshot;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 积存金参考价（上海金 Au(T+D)）。
 *
 * <p><b>为什么用 Au(T+D) 而不是某家银行的积存金牌价</b>：
 * 各银行积存金报价都是「上海金 ± 各自点差」，点差千分之几且互相不同。
 * 模拟盘用上海金做基准、用费率参数模拟点差，换一家银行只改配置，不用换行情源。
 *
 * <p>行情源：新浪 {@code gds_AUTD}（上海黄金交易所黄金延期），实测可用；
 * 东财 push2 的 SGE 接口（secid=118.Au99.99）与新浪 {@code gds_Au9999} 均返回空，不可用。
 *
 * <p>Au(T+D) 与 Au99.99 现货价差通常在 1~2 元/克（约 0.2%）以内，
 * 作为模拟盘参考价足够；要求逐克对齐某银行实盘价时，可把偏差并进费率参数。
 */
@Component
public class GoldQuoteClient {

    private static final Logger log = LoggerFactory.getLogger(GoldQuoteClient.class);

    private static final Charset GBK = Charset.forName("GBK");

    /** 新浪黄金延期（Au T+D）实时行情 */
    private static final String SINA_AUTD =
            "https://hq.sinajs.cn/list=gds_AUTD";

    /** 现价合理区间（元/克），防解析错位把别的字段当价格 */
    private static final double PRICE_MIN = 100.0;
    private static final double PRICE_MAX = 5000.0;

    @Value("${sim.gold.quote-url:https://hq.sinajs.cn/list=gds_AUTD}")
    private String quoteUrl;

    private final ObjectMapper mapper;
    private final HttpClient http;

    /** 5 分钟缓存：金价盘中变化远慢于股票，1 个请求也足够轻 */
    private final Cache<String, QuoteSnapshot> cache = Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(4)
            .build();

    public GoldQuoteClient(ObjectMapper mapper) {
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build();
    }

    /**
     * 取积存金参考价。失败返回 null——调用方按「取不到行情」处理，绝不编造价格。
     */
    public QuoteSnapshot fetchGoldQuote() {
        QuoteSnapshot cached = cache.getIfPresent("AUTD");
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            QuoteSnapshot again = cache.getIfPresent("AUTD");
            if (again != null) {
                return again;
            }
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(quoteUrl))
                        .timeout(Duration.ofSeconds(8))
                        .header("Referer", "https://finance.sina.com.cn")
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200) {
                    log.warn("金价行情返回 HTTP {}", resp.statusCode());
                    return null;
                }
                String body = new String(resp.body(), GBK);
                QuoteSnapshot q = parse(body);
                if (q != null) {
                    cache.put("AUTD", q);
                }
                return q;
            } catch (Exception ex) {
                log.warn("金价行情拉取失败：{}", ex.getMessage());
                return null;
            }
        }
    }

    /** 解析新浪 gds_ 格式：var hq_str_gds_AUTD="价格,...";（首个字段是最新价，元/克） */
    QuoteSnapshot parse(String body) {
        if (body == null) {
            return null;
        }
        int start = body.indexOf('"');
        int end = body.lastIndexOf('"');
        if (start < 0 || end <= start) {
            log.warn("金价行情格式异常：{}", abbreviate(body));
            return null;
        }
        String[] parts = body.substring(start + 1, end).split(",");
        if (parts.length < 5) {
            log.warn("金价行情字段不足：{}", abbreviate(body));
            return null;
        }
        double price;
        try {
            price = Double.parseDouble(parts[0].trim());
        } catch (NumberFormatException ex) {
            log.warn("金价行情价格字段非法：{}", parts[0]);
            return null;
        }
        if (!(price >= PRICE_MIN && price <= PRICE_MAX)) {
            log.warn("金价 {} 超出合理区间 [{},{}]，疑似解析错位，丢弃", price, PRICE_MIN, PRICE_MAX);
            return null;
        }
        return new QuoteSnapshot(
                com.yan.stockreview.sim.AShareRules.GOLD_CODE,
                "积存金(上海金AuT+D)",
                com.yan.stockreview.sim.AShareRules.GOLD_SECID,
                "SGE",
                price,
                null, null, null, null);
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 120 ? s : s.substring(0, 120) + "...");
    }
}
