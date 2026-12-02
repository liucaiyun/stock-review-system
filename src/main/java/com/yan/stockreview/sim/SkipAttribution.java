package com.yan.stockreview.sim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「为什么不动」的归因统计。
 *
 * <p><b>问题</b>：{@code SimDecision} 每轮只存一条汇总（例如「评估 40 只候选，无一只满足建仓条件」），
 * 但这个结论对交易者没有用——他真正想知道的是「差在哪一步」「哪只票最接近买点」。
 *
 * <p><b>做法</b>：在评估候选池的同时，把每只票被淘汰的原因按<b>同一条判定链</b>归类。
 * 判定链的顺序决定了归因结果，必须和 {@link SimRuleEngine#evaluate} 的真实逻辑一致，
 * 否则统计出来的原因是在编故事：
 * <ol>
 *   <li>日 K 不足 60 根 → 数据不足</li>
 *   <li>趋势门未过（需 MA20&gt;MA60 且收盘&gt;MA20）</li>
 *   <li>分歧日（振幅&gt;8% 且实体&lt;2%）</li>
 *   <li>共振零件数不足门槛</li>
 *   <li>已是持仓（本轮不再加仓）</li>
 *   <li>资金/仓位限制</li>
 * </ol>
 *
 * <p><b>「最接近买入」的判定</b>：共振票数最多的那几只。它们离买点只差一个条件，
 * 是第二天最该关注的对象——这比任何统计数字都更有行动价值。
 */
public final class SkipAttribution {

    /** 归类桶，顺序即展示顺序（越靠前越「接近买点」） */
    public enum Reason {
        DIVERGENCE("分歧日被纪律拦下"),
        TREND_GATE("趋势门未过"),
        NEAR_MISS("差一个零件共振"),
        NO_RESONANCE("共振零件不足"),
        HELD("已在持仓，本轮不加"),
        NO_DATA("日K不足 60 根"),
        OTHER("其它");

        private final String label;

        Reason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 一只候选的归因结果 */
    public record Item(String code, String name, Reason reason, int buyVotes, int sellVotes,
                       String detail, boolean trendGate) {}

    /** 一只「最接近买入」的票 */
    public record NearMiss(String code, String name, int buyVotes, String detail) {}

    private final Map<Reason, Integer> counts = new LinkedHashMap<>();
    private final List<Item> items = new ArrayList<>();
    private final List<NearMiss> nearMisses = new ArrayList<>();

    public void add(Item item) {
        if (item == null) {
            return;
        }
        items.add(item);
        counts.merge(item.reason(), 1, Integer::sum);
        // 差一个零件（buyVotes 达到门槛-1 且非其他硬性拦截）→ 记为最接近
        if (item.reason() == Reason.NEAR_MISS || item.reason() == Reason.TREND_GATE
                || item.reason() == Reason.DIVERGENCE) {
            nearMisses.add(new NearMiss(item.code(), item.name(), item.buyVotes(), item.detail()));
        }
    }

    public int total() {
        return items.size();
    }

    public boolean isEmpty() {
        return items.isEmpty();
    }

    /** 归类统计，按数量倒序。 */
    public List<Map<String, Object>> buckets() {
        List<Map<String, Object>> out = new ArrayList<>();
        counts.entrySet().stream()
                .sorted(Map.Entry.<Reason, Integer>comparingByValue().reversed())
                .forEach(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("reason", e.getKey().name());
                    m.put("label", e.getKey().label());
                    m.put("count", e.getValue());
                    m.put("pct", total() == 0 ? 0.0 : round1(e.getValue() * 100.0 / total()));
                    out.add(m);
                });
        return out;
    }

    /**
     * 「最接近买入」的前 N 只。
     *
     * <p>排序依据：共振票数优先（离门槛最近的排前面），同票数时保留原始顺序，
     * 不做二级猜测——强行按选池评分排会让结果看起来精确，其实是假的。
     */
    public List<NearMiss> closest(int n) {
        List<NearMiss> copy = new ArrayList<>(nearMisses);
        copy.sort(Comparator.comparingInt(NearMiss::buyVotes).reversed());
        return copy.subList(0, Math.min(n, copy.size()));
    }

    /** 一行摘要，例如「40 只中：趋势门未过 18、共振不足 12、分歧日 7」。 */
    public String oneLine() {
        if (counts.isEmpty()) {
            return "本轮无候选被评估";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(total()).append(" 只中：");
        List<String> parts = new ArrayList<>();
        counts.entrySet().stream()
                .sorted(Map.Entry.<Reason, Integer>comparingByValue().reversed())
                .limit(4)
                .forEach(e -> parts.add(e.getKey().label() + " " + e.getValue()));
        sb.append(String.join("、", parts));
        return sb.toString();
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
