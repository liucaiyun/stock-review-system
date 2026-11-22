package com.yan.stockreview.sim;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 全 A 股列表 + 基本面数据抓取（多源组合）。
 *
 * <p><b>为什么不用东财 push2/clist</b>：这个接口一次就能返回全市场市值/PE/PB/ROE，看起来最省事，
 * 但在国内部分网络环境下（尤其走代理时）TCP 连上之后直接不给响应，
 * 换分片域名、加 Referer、降频都不解决。选池是整套系统的入口，不能押在一个可能不通的接口上。
 *
 * <p>所以改用三个都能通的源，各负责一段：
 * <ol>
 *   <li><b>新浪 Market_Center</b>：全 A 列表（代码/名称/现价/PE/PB/总市值/成交额）。</li>
 *   <li><b>东财 RPT_LICO_FN_CPD</b>：业绩报表（ROE/净利润/净利润同比）——「基本面好」的判据。</li>
 *   <li><b>东财 RPT_F10_ORG_BASICINFO</b>：行业归属——「行业龙头」的判据。</li>
 * </ol>
 *
 * <p>三者靠股票代码 join。为了不把 5000 多只全查一遍，只给市值前 N 只补数据，
 * 因为小市值票本来就进不了「龙头」候选。
 *
 * <p><b>任何一路失败都不致命</b>：ROE 缺失时选池降级为只看市值/PE/流动性，
 * 行业缺失时退化为「全市场按市值排名」。宁可少一道筛子，也不能因为一个接口挂了就整天不能决策。
 */
@Component
public class UniverseClient {

    private static final Logger log = LoggerFactory.getLogger(UniverseClient.class);

    /** 新浪全 A 列表（node=hs_a），按总市值降序 */
    private static final String SINA_LIST = "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php"
            + "/Market_Center.getHQNodeData?page=%d&num=%d&sort=mktcap&asc=0&node=hs_a&symbol=&_s_r_a=page";

    /** 东财业绩报表：ROE / 净利润 / 同比 */
    private static final String EM_PERF = "https://datacenter-web.eastmoney.com/api/data/v1/get"
            + "?reportName=RPT_LICO_FN_CPD"
            + "&columns=SECURITY_CODE,SECURITY_NAME_ABBR,WEIGHTAVG_ROE,PARENT_NETPROFIT,YSTZ,SJLTZ"
            + "&filter=(REPORTDATE%%3D%%27%s%%27)"
            + "&pageNumber=%d&pageSize=%d&sortColumns=WEIGHTAVG_ROE&sortTypes=-1&source=WEB&client=WEB";

    /** 东财行业归属（批量 in 查询时动态拼接，见 {@link #fetchIndustries}） */

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";

    private static final Charset GBK = Charset.forName("GBK");

    private final HttpClient http;
    private final ObjectMapper mapper;

    /** 串行锁：选池要连打几十页，并发只会被限流 */
    private final Object lock = new Object();

    public UniverseClient(ObjectMapper mapper) {
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** 全 A 一行数据 */
    public record Row(
            String code, String name,
            Double price, Double pctChange, Double amount,
            Double totalCap, Double floatCap,
            Double pe, Double pb,
            Double roe, Double netProfit, Double profitGrowth,
            String industry
    ) {
        public String secid() {
            return (code.startsWith("6") || code.startsWith("5")) ? "1." + code : "0." + code;
        }
    }

    /**
     * 拉全市场列表（按总市值降序），并给前 N 只补 ROE 与行业。
     *
     * @param maxStocks 最多取多少只（按市值从大到小）。1500 只已覆盖所有可能入选的龙头
     */
    public List<Row> fetchUniverse(int maxStocks) {
        synchronized (lock) {
            Map<String, Raw> raw = new LinkedHashMap<>();
            int page = 1;
            int pageSize = 100;
            int emptyStreak = 0;
            while (raw.size() < maxStocks && page <= 60) {
                List<Raw> chunk = fetchSinaPage(page, pageSize);
                if (chunk.isEmpty()) {
                    emptyStreak++;
                    if (emptyStreak >= 3) {
                        log.warn("新浪列表连续 3 页取空，停止（已得 {} 只）", raw.size());
                        break;
                    }
                    sleep(600L * emptyStreak);
                    page++;
                    continue;
                }
                emptyStreak = 0;
                for (Raw r : chunk) {
                    raw.putIfAbsent(r.code, r);
                }
                if (chunk.size() < pageSize) {
                    break;   // 最后一页
                }
                page++;
                sleep(110L);
            }
            List<Raw> list = new ArrayList<>(raw.values());
            list.sort(Comparator.comparingDouble((Raw r) -> nz(r.totalCap)).reversed());
            if (list.size() > maxStocks) {
                list = new ArrayList<>(list.subList(0, maxStocks));
            }
            log.info("全 A 列表拉取完成：{} 只（{} 页）", list.size(), page);
            if (list.isEmpty()) {
                return List.of();
            }

            // 只给市值前 N 只补基本面，省请求。600 只足够覆盖所有可能入选的龙头
            List<String> topCodes = list.stream().limit(600).map(r -> r.code).toList();
            Map<String, Perf> perf = fetchPerformance(topCodes);
            Map<String, String> industries = fetchIndustries(topCodes);

            List<Row> out = new ArrayList<>(list.size());
            for (Raw r : list) {
                Perf p = perf.get(r.code);
                out.add(new Row(r.code, r.name, r.price, r.pctChange, r.amount,
                        r.totalCap, r.floatCap, r.pe, r.pb,
                        p == null ? null : p.roe,
                        p == null ? null : p.netProfit,
                        p == null ? null : p.profitGrowth,
                        industries.get(r.code)));
            }
            return out;
        }
    }

    /**
     * 拉业绩报表（ROE / 净利润 / 同比）。
     *
     * <p>报告期要按披露节奏推算：现在 11 月，三季报已出但年报没有；
     * 直接查 12-31 会得到空结果，所以候选期从近往远退，谁有数据用谁。
     */
    private Map<String, Perf> fetchPerformance(List<String> wanted) {
        Map<String, Perf> all = new LinkedHashMap<>();
        for (String period : candidatePeriods()) {
            try {
                int pages = fetchPerfPages(period, all);
                if (!all.isEmpty()) {
                    log.info("业绩报表 {}：{} 只（{} 页）", period, all.size(), pages);
                    break;
                }
            } catch (Exception ex) {
                log.debug("取业绩报表 {} 失败：{}", period, ex.getMessage());
            }
        }
        if (all.isEmpty()) {
            log.warn("业绩报表全部取空，ROE/净利润门槛将跳过（选池退化为市值/PE/流动性）");
            return all;
        }
        // 只保留关心的代码，减少内存
        Map<String, Perf> keep = new LinkedHashMap<>();
        for (String code : wanted) {
            Perf p = all.get(code);
            if (p != null) {
                keep.put(code, p);
            }
        }
        return keep;
    }

    /** 候选报告期：从近往远 */
    private List<String> candidatePeriods() {
        LocalDate now = LocalDate.now();
        int y = now.getYear();
        int m = now.getMonthValue();
        List<String> out = new ArrayList<>();
        if (m >= 11) {
            out.add(y + "-09-30");
            out.add(y + "-06-30");
            out.add((y - 1) + "-12-31");
        } else if (m >= 9) {
            out.add(y + "-06-30");
            out.add(y + "-03-31");
            out.add((y - 1) + "-12-31");
        } else if (m >= 5) {
            out.add(y + "-03-31");
            out.add((y - 1) + "-12-31");
        } else {
            out.add((y - 1) + "-09-30");
            out.add((y - 1) + "-06-30");
        }
        return out;
    }

    private int fetchPerfPages(String period, Map<String, Perf> into) {
        int page = 1;
        int lastPage = 0;
        while (page <= 12) {
            String url = String.format(EM_PERF, period, page, 500);
            JsonNode root = requestJson(url);
            if (root == null) {
                break;
            }
            JsonNode result = root.path("result");
            JsonNode arr = result.path("data");
            if (!arr.isArray() || arr.isEmpty()) {
                break;
            }
            for (JsonNode n : arr) {
                String code = text(n, "SECURITY_CODE");
                if (code == null) {
                    continue;
                }
                into.putIfAbsent(code, new Perf(
                        num(n, "WEIGHTAVG_ROE"),
                        num(n, "PARENT_NETPROFIT"),
                        num(n, "SJLTZ")));
            }
            lastPage = page;
            int totalPages = result.path("pages").asInt(1);
            if (page >= totalPages) {
                break;
            }
            page++;
            sleep(140L);
        }
        return lastPage;
    }

    /**
     * 行业归属：用 {@code SECURITY_CODE in (...)} 批量精确查，每批 100 只。
     *
     * <p>为什么不顺序扫全表：行业表 5000 多只按代码排序，前 600 大市值票散落其中，
     * 顺序扫要翻十几页才能凑齐几家；批量 in 查询 6 次就能拿全，快一个数量级。
     */
    private Map<String, String> fetchIndustries(List<String> wanted) {
        Map<String, String> map = new LinkedHashMap<>();
        if (wanted.isEmpty()) {
            return map;
        }
        int batch = 100;
        for (int i = 0; i < wanted.size(); i += batch) {
            List<String> part = wanted.subList(i, Math.min(i + batch, wanted.size()));
            // 双引号必须编码成 %22：URI 里 " 是非法字符，直接拼会让 URI.create 抛异常，
            // 而这个异常会被上层吞掉，表现为「命中 0 只」——排查起来非常像接口不通。
            String codes = part.stream().map(c -> "%22" + c + "%22")
                    .collect(java.util.stream.Collectors.joining(","));
            String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
                    + "?reportName=RPT_F10_ORG_BASICINFO"
                    + "&columns=SECURITY_CODE,BOARD_NAME_1LEVEL"
                    + "&filter=(SECURITY_CODE%20in%20(" + codes + "))"
                    + "&pageNumber=1&pageSize=500&source=HSF10&client=PC";
            JsonNode root = requestJson(url);
            if (root == null) {
                continue;
            }
            for (JsonNode n : root.path("result").path("data")) {
                String code = text(n, "SECURITY_CODE");
                String ind = text(n, "BOARD_NAME_1LEVEL");
                if (code != null && ind != null) {
                    map.put(code, ind);
                }
            }
            sleep(150L);
        }
        log.info("行业归属：命中 {}/{} 只", map.size(), wanted.size());
        return map;
    }

    /** 新浪一页 */
    private List<Raw> fetchSinaPage(int page, int num) {
        String url = String.format(SINA_LIST, page, num);
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", UA)
                        .header("Referer", "https://finance.sina.com.cn")
                        .GET().build();
                HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200 || resp.body() == null || resp.body().length == 0) {
                    sleep(500L * attempt);
                    continue;
                }
                String body = new String(resp.body(), GBK);
                JsonNode arr = mapper.readTree(body);
                if (!arr.isArray()) {
                    sleep(500L * attempt);
                    continue;
                }
                List<Raw> out = new ArrayList<>();
                for (JsonNode n : arr) {
                    Raw r = parseSina(n);
                    if (r != null) {
                        out.add(r);
                    }
                }
                return out;
            } catch (Exception ex) {
                log.debug("新浪第 {} 页第 {} 次失败：{}", page, attempt, ex.getMessage());
                sleep(500L * attempt);
            }
        }
        return List.of();
    }

    private Raw parseSina(JsonNode n) {
        String code = text(n, "code");
        if (code == null || code.length() != 6) {
            return null;
        }
        Double price = num(n, "trade");
        if (price == null || price <= 0) {
            return null;
        }
        // 新浪 mktcap / nmc 单位是「万元」
        Double capWan = num(n, "mktcap");
        Double nmcWan = num(n, "nmc");
        return new Raw(
                code,
                text(n, "name"),
                price,
                num(n, "changepercent"),
                num(n, "amount"),
                capWan == null ? null : capWan * 10000.0,
                nmcWan == null ? null : nmcWan * 10000.0,
                num(n, "per"),
                num(n, "pb")
        );
    }

    private JsonNode requestJson(String url) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", UA)
                        .header("Referer", "https://data.eastmoney.com")
                        .GET().build();
                HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200 || resp.body() == null || resp.body().length == 0) {
                    sleep(500L * attempt);
                    continue;
                }
                String body = new String(resp.body(), java.nio.charset.StandardCharsets.UTF_8);
                JsonNode root = mapper.readTree(body);
                if (!root.path("success").asBoolean(false)) {
                    sleep(400L * attempt);
                    continue;
                }
                return root;
            } catch (Exception ex) {
                log.debug("datacenter 请求失败（第 {} 次）：{}", attempt, ex.getMessage());
                sleep(500L * attempt);
            }
        }
        return null;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        String s = v.asText();
        return (s == null || s.isBlank() || "-".equals(s)) ? null : s.trim();
    }

    private static Double num(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        if (v.isNumber()) {
            return v.asDouble();
        }
        String s = v.asText();
        if (s == null || s.isBlank() || "-".equals(s) || "null".equalsIgnoreCase(s)) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Raw(String code, String name, Double price, Double pctChange, Double amount,
                       Double totalCap, Double floatCap, Double pe, Double pb) {}

    private record Perf(Double roe, Double netProfit, Double profitGrowth) {}
}
