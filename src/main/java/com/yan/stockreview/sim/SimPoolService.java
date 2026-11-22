package com.yan.stockreview.sim;

import com.yan.stockreview.entity.SimCandidate;
import com.yan.stockreview.repository.SimCandidateRepository;
import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 每日候选池筛选：从全 A 里挑出「龙头 + 基本面合格」的几十只。
 *
 * <p>这是整套系统最关键的取舍。<b>不可能每 30 分钟扫全市场</b>——
 * 5900 只票各拉 180 根日 K，一轮就是几千次请求，行情源会掐断、机器也扛不住。
 * 所以拆成两层：低频（每天一次）筛池，高频（每 30 分钟）只在池内跑策略。
 *
 * <p>筛选标准按「龙头、不要杂毛」来定，逐条都有理由：
 * <ol>
 *   <li><b>剔除 ST / *ST</b>：这类票有退市风险，且涨跌停只有 5%，波动逻辑和正常股不同。</li>
 *   <li><b>必须盈利</b>：净利润为正。亏损股的 PE 是负的，估值讨论没有意义。</li>
 *   <li><b>ROE ≥ 8%</b>：长期赚钱能力的最低线。低于这个数，谈不上「基本面好」。</li>
 *   <li><b>总市值 ≥ 200 亿</b>：这是「龙头」的硬门槛。小市值票容易被资金操纵，走势和基本面脱节。</li>
 *   <li><b>成交额 ≥ 1 亿</b>：流动性门槛。模拟盘要能真的买进卖出，一天只成交几千万的票，滑点会吃掉全部收益。</li>
 *   <li><b>行业内市值排名前 3 且占行业前 15%</b>：真正的行业龙头，而不是「同行业里随便一只」。</li>
 *   <li><b>单行业最多 2 只</b>：避免同涨同跌的伪分散（你现有持仓 6 只里 5 只是科技成长方向，就是这个问题）。</li>
 *   <li><b>PE ≤ 60</b>：上限，排除极端泡沫估值。不设下限（周期股低 PE 是正常的）。</li>
 * </ol>
 *
 * <p>最后按综合评分取前 N 只（默认 50），评分里市值权重最高——因为「龙头」本身就是市值定义的。
 */
@Service
public class SimPoolService {

    private static final Logger log = LoggerFactory.getLogger(SimPoolService.class);

    /** 总市值门槛（元）：200 亿 */
    @Value("${sim.pool.min-market-cap:20000000000}")
    private double minMarketCap;

    /** 流动性门槛（元）：1 亿成交额 */
    @Value("${sim.pool.min-amount:100000000}")
    private double minAmount;

    /** ROE 门槛（%） */
    @Value("${sim.pool.min-roe:8}")
    private double minRoe;

    /** PE 上限 */
    @Value("${sim.pool.max-pe:60}")
    private double maxPe;

    /** 池容量 */
    @Value("${sim.pool.size:50}")
    private int poolSize;

    /** 单行业最大只数 */
    @Value("${sim.pool.max-per-industry:2}")
    private int maxPerIndustry;

    /** 行业内市值排名上限 */
    @Value("${sim.pool.industry-rank-max:3}")
    private int industryRankMax;

    private final UniverseClient universeClient;
    private final SimCandidateRepository candidateRepo;

    public SimPoolService(UniverseClient universeClient, SimCandidateRepository candidateRepo) {
        this.universeClient = universeClient;
        this.candidateRepo = candidateRepo;
    }

    /**
     * 确保当天有池。已有则直接返回，不重复拉接口。
     *
     * @param force true 时强制重建
     */
    @Transactional
    public List<SimCandidate> ensurePool(Long accountId, boolean force) {
        LocalDate today = TradingCalendar.lastTradingDay(LocalDate.now());
        if (!force) {
            List<SimCandidate> existing = candidateRepo.findByAccountIdAndPoolDateOrderByScoreDesc(accountId, today);
            if (!existing.isEmpty()) {
                return existing;
            }
        }
        List<SimCandidate> built = buildPool(accountId, today);
        if (built.isEmpty()) {
            // 拉不到数据时回退到上一个有池的交易日，绝不让一次限流导致整天不能决策
            List<SimCandidate> fallback = latestExistingPool(accountId);
            if (!fallback.isEmpty()) {
                log.warn("今日选池失败（可能被限流），回退到 {} 的池（{} 只）",
                        fallback.get(0).getPoolDate(), fallback.size());
            }
            return fallback;
        }
        candidateRepo.deleteByAccountIdAndPoolDate(accountId, today);
        // 必须立刻 flush：派生删除是批量语句，Hibernate 默认会把「批量删除」排在「插入」之后，
        // 于是 insert 时旧行还在，撞上 (accountId, poolDate, code) 唯一约束。
        candidateRepo.flush();
        candidateRepo.saveAll(built);
        log.info("选池完成 account={} date={} 数量={}", accountId, today, built.size());
        return built;
    }

    private List<SimCandidate> latestExistingPool(Long accountId) {
        // 简单向前找 10 个交易日
        LocalDate d = LocalDate.now();
        for (int i = 0; i < 10; i++) {
            List<SimCandidate> list = candidateRepo.findByAccountIdAndPoolDateOrderByScoreDesc(accountId, d);
            if (!list.isEmpty()) {
                return list;
            }
            d = d.minusDays(1);
        }
        return List.of();
    }

    /** 真正的筛选逻辑 */
    @Transactional
    public List<SimCandidate> buildPool(Long accountId, LocalDate poolDate) {
        // 按市值降序取前 1500 只：所有可能入选的龙头都在里面，省时间也省请求
        List<UniverseClient.Row> rows = universeClient.fetchUniverse(1500);
        if (rows.isEmpty()) {
            return List.of();
        }

        // 基本面数据是否可用：ROE 全缺时不能让整个池变空，
        // 否则一旦财报接口挂掉，系统就彻底不能决策了。此时降级为「只看市值/PE/流动性」。
        boolean hasFundamentals = rows.stream().anyMatch(r -> r.roe() != null || r.netProfit() != null);
        if (!hasFundamentals) {
            log.warn("ROE/净利润数据缺失，选池降级为仅按市值/PE/流动性筛选（仍保留龙头判定）");
        }

        // 1) 硬性过滤
        List<UniverseClient.Row> passed = new ArrayList<>();
        for (UniverseClient.Row r : rows) {
            if (!passesHardFilter(r, hasFundamentals)) {
                continue;
            }
            passed.add(r);
        }
        if (passed.isEmpty()) {
            return List.of();
        }

        // 2) 行业分组与市值排名
        // 行业数据可能整体缺失（接口挂掉），此时若仍按「行业」分组，所有票会挤进同一个
        // 「未分类」组，行业内排名就变成全市场排名，再叠加「前 3 名」限制会把 400 多只筛成 3 只。
        // 所以先看行业覆盖率，太低就退化为「按全市场市值排名取前 N」，并放宽单行业限流。
        long withIndustry = passed.stream().filter(r -> r.industry() != null && !r.industry().isBlank()).count();
        boolean industryUsable = withIndustry >= Math.max(30, passed.size() * 0.5);
        if (!industryUsable) {
            log.warn("行业数据覆盖不足（{}/{}），选池降级为按全市场市值排名", withIndustry, passed.size());
        }

        Map<String, List<UniverseClient.Row>> byIndustry = new LinkedHashMap<>();
        for (UniverseClient.Row r : passed) {
            String ind = industryUsable
                    ? (r.industry() == null ? "未分类" : r.industry())
                    : "全市场";
            byIndustry.computeIfAbsent(ind, k -> new ArrayList<>()).add(r);
        }
        for (List<UniverseClient.Row> list : byIndustry.values()) {
            list.sort(Comparator.comparing((UniverseClient.Row r) -> nz(r.totalCap())).reversed());
        }
        Map<String, Integer> rankMap = new LinkedHashMap<>();
        Map<String, Integer> peerMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<UniverseClient.Row>> e : byIndustry.entrySet()) {
            int size = e.getValue().size();
            for (int i = 0; i < size; i++) {
                rankMap.put(e.getValue().get(i).code(), i + 1);
                peerMap.put(e.getValue().get(i).code(), size);
            }
        }

        // 3) 龙头判定 + 评分
        List<Scored> scored = new ArrayList<>();
        for (UniverseClient.Row r : passed) {
            int rank = rankMap.getOrDefault(r.code(), 999);
            int peers = peerMap.getOrDefault(r.code(), 0);
            if (industryUsable) {
                // 行业模式下，没有行业数据的票无法判断是否龙头，直接排除
                // （它们多半排在市值 600 名之外，本来也不该进候选池）
                if (r.industry() == null || r.industry().isBlank()) {
                    continue;
                }
                // 真正的行业内龙头：前 3 名，且占行业前 15%
                if (rank > industryRankMax) {
                    continue;
                }
                if (peers >= 7 && (double) rank / peers > 0.15 + 0.001) {
                    continue;
                }
            } else {
                // 降级模式：全市场市值排名前 200 名算龙头
                if (rank > 200) {
                    continue;
                }
            }
            double score = score(r, rank, peers, industryUsable);
            scored.add(new Scored(r, rank, peers, score, reasons(r, rank, peers, industryUsable)));
        }
        scored.sort(Comparator.comparingDouble((Scored s) -> s.score).reversed());

        // 4) 单行业限流，取前 N
        Map<String, Integer> industryCount = new LinkedHashMap<>();
        List<SimCandidate> out = new ArrayList<>();
        Set<String> usedIndustries = new HashSet<>();
        int perIndustryLimit = industryUsable ? maxPerIndustry : poolSize;
        for (Scored s : scored) {
            if (out.size() >= poolSize) {
                break;
            }
            String ind = industryUsable
                    ? (s.row.industry() == null ? "未分类" : s.row.industry())
                    : "全市场";
            int used = industryCount.getOrDefault(ind, 0);
            if (used >= perIndustryLimit) {
                continue;
            }
            industryCount.put(ind, used + 1);
            usedIndustries.add(ind);
            out.add(toEntity(accountId, poolDate, s));
        }
        log.info("选池：全A {} 只 → 硬过滤 {} 只 → 龙头 {} 只 → 入池 {} 只（覆盖 {} 个行业，行业模式={}）",
                rows.size(), passed.size(), scored.size(), out.size(), usedIndustries.size(),
                industryUsable ? "行业排名" : "全市场排名");
        return out;
    }

    private boolean passesHardFilter(UniverseClient.Row r, boolean hasFundamentals) {
        String name = r.name() == null ? "" : r.name();
        // 1. 剔除 ST / 退市
        if (AShareRules.isSt(name) || name.contains("退")) {
            return false;
        }
        // 2. 剔除 ETF/基金（这不是股票，且没有基本面数据）
        if (AShareRules.isFund(r.code())) {
            return false;
        }
        // 3. 剔除北交所（流动性差异大，模拟盘滑点失真）
        if (AShareRules.isBeijing(r.code())) {
            return false;
        }
        // 4. 必须有盈利（净利润 > 0）。数据缺失时跳过这项，不让接口故障变成空池
        if (hasFundamentals && r.netProfit() != null && r.netProfit() <= 0) {
            return false;
        }
        // 5. ROE 门槛（数据缺失时跳过）
        if (hasFundamentals && r.roe() != null && r.roe() < minRoe) {
            return false;
        }
        // 6. 市值门槛（龙头硬门槛，永远生效）
        if (nz(r.totalCap()) < minMarketCap) {
            return false;
        }
        // 7. 流动性门槛（永远生效：模拟盘要能真的买卖）
        if (nz(r.amount()) < minAmount) {
            return false;
        }
        // 8. PE 上限（负 PE 已由净利润排除；这里只挡极端泡沫）
        if (r.pe() != null && r.pe() > maxPe) {
            return false;
        }
        return true;
    }

    /**
     * 综合评分（0~100）。
     *
     * <p>权重设计的理由：龙头地位（市值）给 35 分，是最高的一项——
     * 因为「买龙头」这个前提本身就是用市值定义的，不能一边说买龙头一边按 ROE 排序。
     * 盈利能力（ROE）25 分、规模效应（净利润绝对额）15 分、估值合理 15 分、流动性 10 分。
     */
    private double score(UniverseClient.Row r, int rank, int peers, boolean industryUsable) {
        // 市值分：对数刻度，200 亿→0 分左右，2 万亿→35 分
        double cap = nz(r.totalCap());
        double capScore = clamp(Math.log10(cap / 1e10) / Math.log10(2000.0), 0, 1) * 35;
        // 行业排名加分：第 1 名满分。降级模式下排名是全市场口径，不给这项加分（否则等于重复奖励市值）
        double rankBonus = 0;
        if (industryUsable) {
            rankBonus = rank == 1 ? 5 : (rank == 2 ? 3 : 1);
        }
        // ROE：8%→0，30%→25。数据缺失时给中位分 12，避免接口故障把所有票拉到同一底线
        double roeScore;
        if (r.roe() == null) {
            roeScore = 12;
        } else {
            roeScore = clamp((r.roe() - 8) / 22.0, 0, 1) * 25;
        }
        // 净利润绝对额：10 亿→0，1000 亿→15。缺失时给 7
        double profitScore;
        if (r.netProfit() == null) {
            profitScore = 7;
        } else {
            profitScore = clamp(Math.log10(Math.max(nz(r.netProfit()), 1e9) / 1e9) / 3.0, 0, 1) * 15;
        }
        // 估值：PE 10~25 最舒服，过高或过低都扣分
        double pe = r.pe() == null ? 25 : r.pe();
        double peScore;
        if (pe <= 0) {
            peScore = 0;
        } else if (pe < 10) {
            peScore = 10; // 低 PE 可能是周期顶，不给满分
        } else if (pe <= 25) {
            peScore = 15;
        } else {
            peScore = clamp((60 - pe) / 35.0, 0, 1) * 15;
        }
        // 流动性：1 亿→0，50 亿→10
        double amountScore = clamp(Math.log10(Math.max(nz(r.amount()), 1e8) / 1e8) / Math.log10(50.0), 0, 1) * 10;
        // 成长加分（净利润同比为正）
        double growthBonus = 0;
        if (r.profitGrowth() != null && r.profitGrowth() > 0) {
            growthBonus = clamp(r.profitGrowth() / 50.0, 0, 1) * 5;
        }
        double total = capScore + rankBonus + roeScore + profitScore + peScore + amountScore + growthBonus;
        return Math.round(Math.min(total, 100) * 10) / 10.0;
    }

    private String reasons(UniverseClient.Row r, int rank, int peers, boolean industryUsable) {
        List<String> parts = new ArrayList<>();
        parts.add(String.format("%.0f亿市值", nz(r.totalCap()) / 1e8));
        if (industryUsable) {
            if (rank == 1) {
                parts.add("行业第1");
            } else {
                parts.add("行业第" + rank + "/" + peers);
            }
        } else {
            parts.add("全市场第" + rank + "大市值");
        }
        if (r.roe() != null) {
            parts.add(String.format("ROE %.1f%%", r.roe()));
        }
        if (r.pe() != null && r.pe() > 0) {
            parts.add(String.format("PE %.1f", r.pe()));
        }
        if (r.profitGrowth() != null) {
            parts.add(String.format("净利同比 %+.1f%%", r.profitGrowth()));
        }
        if (r.industry() != null) {
            parts.add(r.industry());
        }
        return String.join(" · ", parts);
    }

    private SimCandidate toEntity(Long accountId, LocalDate poolDate, Scored s) {
        UniverseClient.Row r = s.row;
        SimCandidate c = new SimCandidate();
        c.setAccountId(accountId);
        c.setPoolDate(poolDate);
        c.setCode(r.code());
        c.setName(r.name());
        c.setMarket(r.secid().startsWith("1.") ? "SH" : "SZ");
        c.setSecid(r.secid());
        c.setIndustry(r.industry());
        c.setTotalMarketCap(r.totalCap());
        c.setFloatMarketCap(r.floatCap());
        c.setPe(r.pe());
        c.setPb(r.pb());
        c.setRoe(r.roe());
        c.setNetProfit(r.netProfit());
        c.setProfitGrowth(r.profitGrowth());
        c.setAmount(r.amount());
        c.setIndustryRank(s.rank);
        c.setIndustryPeerCount(s.peers);
        c.setScore(s.score);
        c.setSelectReason(s.reason);
        c.setEvaluated(false);
        return c;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private record Scored(UniverseClient.Row row, int rank, int peers, double score, String reason) {}
}
