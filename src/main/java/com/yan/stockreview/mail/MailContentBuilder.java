package com.yan.stockreview.mail;

import com.yan.stockreview.entity.SimReport;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 把数据拼成邮件正文。
 *
 * <p>刻意用<b>内联样式</b>而不是外部 CSS：QQ 邮箱、微信内置浏览器、手机客户端
 * 对 {@code <style>} 标签和外链 CSS 的支持差异极大，内联是最稳的。
 *
 * <p>排版原则（邮件和网页不一样）：
 * <ul>
 *   <li>宽度限制在 600px 左右，超过在手机上会横向滚动；</li>
 *   <li>数字用等宽字体，方便竖排对比；</li>
 *   <li>涨红跌绿（A 股语义），但只用浅色底，避免满屏刺眼；</li>
 *   <li>最重要的结论放最上面，细节往下沉——手机上一屏看不完时，至少看到结论。</li>
 * </ul>
 */
@Component
public class MailContentBuilder {

    private static final String RED = "#c02626";
    private static final String GREEN = "#00a854";
    private static final String GRAY = "#8a93a3";
    private static final String BORDER = "#e6e9f0";
    private static final String BLUE = "#165dff";
    /** 积存金通道用金色标识，和股票的蓝色一眼区分开 */
    private static final String GOLD = "#b06b00";

    /** 日报邮件标题 */
    public String dailySubject(SimReport r) {
        String pnl = r.getDayPnlPct() == null ? "" : String.format(" %+.2f%%", r.getDayPnlPct());
        String action = "";
        if (r.getBuyCount() != null && r.getBuyCount() > 0) {
            action += " 买" + r.getBuyCount();
        }
        if (r.getSellCount() != null && r.getSellCount() > 0) {
            action += " 卖" + r.getSellCount();
        }
        if (action.isEmpty()) {
            action = " 未成交";
        }
        return String.format("[复盘] %s%s%s", r.getReportDate(), pnl, action);
    }

    /**
     * 日报 HTML。
     *
     * @param report     当日报告
     * @param attribution 归因归类（可空；来自决策记录的解析）
     * @param nearMisses 最接近买点的票（可空）
     */
    public String dailyHtml(SimReport report, List<Map<String, Object>> attribution,
                            List<String> nearMisses) {
        StringBuilder h = new StringBuilder();
        h.append("<div style=\"font-family:-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;")
                .append("max-width:600px;margin:0 auto;padding:16px;color:#1b1f27;font-size:14px;line-height:1.7;\">");

        // ---------- 头部：当日盈亏 ----------
        double pnl = nz(report.getDayPnl());
        double pnlPct = nz(report.getDayPnlPct());
        String color = pnl > 0 ? RED : (pnl < 0 ? GREEN : GRAY);
        h.append("<div style=\"border-bottom:2px solid ").append(BORDER).append(";padding-bottom:12px;margin-bottom:16px;\">");
        h.append("<div style=\"font-size:13px;color:").append(GRAY).append(";\">")
                .append(esc(String.valueOf(report.getReportDate()))).append(" 模拟盘复盘</div>");
        h.append("<div style=\"font-size:26px;font-weight:600;color:").append(color)
                .append(";font-family:ui-monospace,Consolas,monospace;\">")
                .append(String.format("%+.2f", pnl)).append(" 元</div>");
        h.append("<div style=\"font-size:13px;color:").append(color).append(";\">")
                .append(String.format("%+.2f%%", pnlPct));
        if (report.getBenchmarkPct() != null) {
            h.append("　沪深300 ").append(String.format("%+.2f%%", report.getBenchmarkPct()));
        }
        if (report.getExcessPct() != null) {
            h.append("　超额 ").append(String.format("%+.2f%%", report.getExcessPct()));
        }
        h.append("</div></div>");

        // ---------- 核心：为什么不动 ----------
        boolean noTrade = (report.getBuyCount() == null || report.getBuyCount() == 0)
                && (report.getSellCount() == null || report.getSellCount() == 0);
        boolean whyShown = false;
        if (noTrade && attribution != null && !attribution.isEmpty()) {
            whyShown = true;
            h.append("<div style=\"background:#f7f8fb;border-left:3px solid #165dff;padding:12px 14px;")
                    .append("border-radius:6px;margin-bottom:16px;\">");
            h.append("<div style=\"font-size:13px;font-weight:600;margin-bottom:8px;\">今天为什么没买</div>");
            h.append("<table style=\"width:100%;border-collapse:collapse;font-size:13px;\">");
            for (Map<String, Object> b : attribution) {
                h.append("<tr>");
                h.append("<td style=\"padding:3px 0;color:#4e5969;\">").append(esc(str(b.get("label")))).append("</td>");
                h.append("<td style=\"padding:3px 0;text-align:right;font-family:ui-monospace,Consolas,monospace;\">")
                        .append(str(b.get("count"))).append(" 只</td>");
                h.append("<td style=\"padding:3px 0 3px 12px;text-align:right;color:").append(GRAY)
                        .append(";font-family:ui-monospace,Consolas,monospace;\">")
                        .append(str(b.get("pct"))).append("%</td>");
                h.append("</tr>");
            }
            h.append("</table>");
            if (nearMisses != null && !nearMisses.isEmpty()) {
                h.append("<div style=\"margin-top:10px;padding-top:10px;border-top:1px dashed ").append(BORDER).append(";\">");
                h.append("<div style=\"font-size:12px;color:").append(GRAY).append(";margin-bottom:4px;\">")
                        .append("最接近买点（明天重点看这几只）</div>");
                h.append("<div style=\"font-size:13px;\">").append(esc(String.join("、", nearMisses))).append("</div>");
                h.append("</div>");
            }
            h.append("</div>");
        }

        // ---------- 账户 ----------
        h.append(section("账户"));
        h.append(kvRow("总资产", money(report.getTotalAsset())));
        h.append(kvRow("现金", money(report.getCash())));
        h.append(kvRow("持仓市值", money(report.getPositionValue())));
        h.append(kvRow("持仓只数", str(report.getPositionCount())));
        h.append(kvRow("累计收益", pct(report.getTotalReturnPct())));
        h.append("</div>");

        // ---------- 动作 ----------
        h.append(section("今日动作"));
        h.append(kvRow("买入", str(report.getBuyCount()) + " 笔"));
        h.append(kvRow("卖出", str(report.getSellCount()) + " 笔"));
        h.append(kvRow("决策次数", str(report.getDecisionCount()) + " 次（其中不动 "
                + str(report.getHoldCount()) + " 次）"));
        if (report.getRejectCount() != null && report.getRejectCount() > 0) {
            h.append(kvRow("被拦截", str(report.getRejectCount()) + " 次"));
        }
        h.append("</div>");

        // ---------- 成本 ----------
        h.append(section("成本与纪律"));
        h.append(kvRow("手续费", money(report.getTotalFee())));
        if (report.getRealizedPnl() != null && report.getRealizedPnl() != 0) {
            h.append(kvRow("已实现盈亏", money(report.getRealizedPnl())));
        }
        h.append("</div>");

        // ---------- 报告正文（Markdown 纯文本，转简单段落） ----------
        if (report.getSummary() != null && !report.getSummary().isBlank()) {
            h.append(section("复盘正文"));
            for (String line : report.getSummary().split("\n")) {
                String t = line.trim();
                if (t.isEmpty()) {
                    continue;
                }
                if (t.startsWith("##")) {
                    h.append("<div style=\"font-size:13px;font-weight:600;margin:10px 0 4px;\">")
                            .append(esc(t.replaceAll("^#+\\s*", ""))).append("</div>");
                } else if (t.startsWith("【")) {
                    // 标题行已在邮件头部体现，跳过避免重复
                    continue;
                } else if (whyShown && t.startsWith("为什么不动")) {
                    // 归因卡片已经讲过，正文里再讲一遍是重复。跳过。
                    continue;
                } else {
                    h.append("<div style=\"margin:3px 0;color:#4e5969;\">").append(esc(t)).append("</div>");
                }
            }
            h.append("</div>");
        }

        // ---------- 明日观察 ----------
        if (report.getOutlook() != null && !report.getOutlook().isBlank()) {
            h.append(section("明日观察"));
            h.append("<div style=\"color:#4e5969;white-space:pre-wrap;\">")
                    .append(esc(report.getOutlook())).append("</div></div>");
        }

        h.append("<div style=\"margin-top:20px;padding-top:12px;border-top:1px solid ").append(BORDER)
                .append(";font-size:12px;color:").append(GRAY).append(";\">")
                .append("本邮件由股票复盘系统自动发送，只做记录与对照，不构成投资建议。</div>");
        h.append("</div>");
        return h.toString();
    }

    /**
     * 成交通知 HTML。
     *
     * <p>只用于「策略真的下单了」这一件事。故意不做红/黄配色分级——
     * 成交是中性事件（买不一定是好消息，卖也不一定是坏消息），
     * 用统一的蓝色标识「这是策略的动作记录」，让人一眼认出它不是告警。
     */
    public String tradeHtml(String title, List<String> lines) {
        String accent = "#165dff";
        StringBuilder h = new StringBuilder();
        h.append("<div style=\"font-family:-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;")
                .append("max-width:600px;margin:0 auto;padding:16px;color:#1b1f27;font-size:14px;line-height:1.7;\">");
        h.append("<div style=\"border-left:3px solid ").append(accent).append(";padding:10px 14px;")
                .append("background:#f7f8fb;border-radius:6px;margin-bottom:14px;\">");
        h.append("<div style=\"font-weight:600;font-size:15px;color:").append(accent).append(";\">")
                .append(esc(title)).append("</div></div>");
        h.append("<div>");
        for (String line : lines) {
            h.append("<div style=\"margin:6px 0;\">").append(esc(line)).append("</div>");
        }
        h.append("</div>");
        h.append("<div style=\"margin-top:18px;padding-top:12px;border-top:1px solid ").append(BORDER)
                .append(";font-size:12px;color:").append(GRAY).append(";\">")
                .append("股票复盘系统自动发送，只做记录，不构成投资建议。</div></div>");
        return h.toString();
    }

    // ---------- 积存金（独立通道，独立标题前缀与配色） ----------

    /** 积存金日报标题：标题就带品种前缀，和股票日报混在收件箱里也不会认错 */
    public String goldDailySubject(SimReport r) {
        String pnl = r.getDayPnlPct() == null ? "" : String.format(" %+.2f%%", r.getDayPnlPct());
        String gold = r.getBenchmarkPct() == null ? "" : String.format(" 金价%+.2f%%", r.getBenchmarkPct());
        String action = "";
        if (r.getBuyCount() != null && r.getBuyCount() > 0) {
            action += " 买" + r.getBuyCount();
        }
        if (r.getSellCount() != null && r.getSellCount() > 0) {
            action += " 卖" + r.getSellCount();
        }
        if (action.isEmpty()) {
            action = " 未成交";
        }
        return String.format("【积存金】%s%s%s%s", r.getReportDate(), pnl, gold, action);
    }

    /**
     * 积存金日报 HTML。
     *
     * @param report      当日报告（复用 sim_report，按积存金账户隔离）
     * @param todayActions 当日成交流水（一句话一笔）
     */
    public String goldDailyHtml(SimReport report, List<String> todayActions) {
        StringBuilder h = new StringBuilder();
        h.append("<div style=\"font-family:-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;")
                .append("max-width:600px;margin:0 auto;padding:16px;color:#1b1f27;font-size:14px;line-height:1.7;\">");

        double pnl = nz(report.getDayPnl());
        double pnlPct = nz(report.getDayPnlPct());
        String color = pnl > 0 ? RED : (pnl < 0 ? GREEN : GRAY);
        h.append("<div style=\"border-bottom:2px solid ").append(BORDER).append(";padding-bottom:12px;margin-bottom:16px;\">");
        h.append("<div style=\"font-size:13px;color:").append(GOLD).append(";\">")
                .append(esc(String.valueOf(report.getReportDate()))).append(" 积存金复盘</div>");
        h.append("<div style=\"font-size:26px;font-weight:600;color:").append(color)
                .append(";font-family:ui-monospace,Consolas,monospace;\">")
                .append(String.format("%+.2f", pnl)).append(" 元</div>");
        h.append("<div style=\"font-size:13px;color:").append(color).append(";\">")
                .append(String.format("%+.2f%%", pnlPct));
        if (report.getBenchmarkPct() != null) {
            h.append("　金价 ").append(String.format("%+.2f%%", report.getBenchmarkPct()));
        }
        if (report.getExcessPct() != null) {
            h.append("　相对金价 ").append(String.format("%+.2f%%", report.getExcessPct()));
        }
        h.append("</div>");
        if (report.getMarketNote() != null) {
            h.append("<div style=\"font-size:12px;color:").append(GRAY).append(";margin-top:4px;\">")
                    .append(esc(report.getMarketNote())).append("</div>");
        }
        h.append("</div>");

        h.append(section("账户", GOLD));
        h.append(kvRow("总资产", money(report.getTotalAsset())));
        h.append(kvRow("现金", money(report.getCash())));
        h.append(kvRow("黄金市值", money(report.getPositionValue())));
        h.append(kvRow("持仓", (report.getPositionCount() == null || report.getPositionCount() == 0)
                ? "空仓" : "持有（克数见页面）"));
        h.append(kvRow("累计收益", pct(report.getTotalReturnPct())));
        h.append("</div>");

        h.append(section("今日操作", GOLD));
        if (todayActions == null || todayActions.isEmpty()) {
            h.append("<div style=\"color:#4e5969;\">今天没有成交。积存金不适合频繁进出，没操作本身就是一种操作。</div>");
        } else {
            for (String line : todayActions) {
                h.append("<div style=\"margin:4px 0;\">").append(esc(line)).append("</div>");
            }
        }
        h.append("</div>");

        h.append(section("成本", GOLD));
        h.append(kvRow("点差合计", money(report.getTotalFee())));
        if (report.getRealizedPnl() != null && report.getRealizedPnl() != 0) {
            h.append(kvRow("已实现盈亏", money(report.getRealizedPnl())));
        }
        h.append(kvRow("费用口径", "只有银行点差，已含在成交价里"));
        h.append("</div>");

        if (report.getOutlook() != null && !report.getOutlook().isBlank()) {
            h.append(section("明日要点", GOLD));
            for (String line : report.getOutlook().split("\n")) {
                String t = line.trim();
                if (!t.isEmpty()) {
                    h.append("<div style=\"margin:3px 0;color:#4e5969;\">")
                            .append(esc(t.replaceFirst("^[-•]\\s*", ""))).append("</div>");
                }
            }
            h.append("</div>");
        }

        h.append("<div style=\"margin-top:20px;padding-top:12px;border-top:1px solid ").append(BORDER)
                .append(";font-size:12px;color:").append(GRAY).append(";\">")
                .append("本邮件由积存金模拟盘独立发送（与股票盘分开），只做记录与对照，不构成投资建议。</div>");
        h.append("</div>");
        return h.toString();
    }

    /** 积存金成交通知 HTML（金色标识，和股票的蓝色成交邮件区分） */
    public String goldTradeHtml(String title, List<String> lines) {
        StringBuilder h = new StringBuilder();
        h.append("<div style=\"font-family:-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;")
                .append("max-width:600px;margin:0 auto;padding:16px;color:#1b1f27;font-size:14px;line-height:1.7;\">");
        h.append("<div style=\"border-left:3px solid ").append(GOLD).append(";padding:10px 14px;")
                .append("background:#fffaf0;border-radius:6px;margin-bottom:14px;\">");
        h.append("<div style=\"font-weight:600;font-size:15px;color:").append(GOLD).append(";\">")
                .append(esc(title)).append("</div></div>");
        for (String line : lines) {
            h.append("<div style=\"margin:6px 0;\">").append(esc(line)).append("</div>");
        }
        h.append("<div style=\"margin-top:18px;padding-top:12px;border-top:1px solid ").append(BORDER)
                .append(";font-size:12px;color:").append(GRAY).append(";\">")
                .append("积存金模拟盘自动发送（独立通道），只做记录，不构成投资建议。</div></div>");
        return h.toString();
    }

    // ---------- 小工具 ----------

    private String section(String title) {
        return section(title, BLUE);
    }

    private String section(String title, String accent) {
        return "<div style=\"margin:18px 0 6px;font-size:13px;font-weight:600;color:#1b1f27;"
                + "border-left:3px solid " + accent + ";padding-left:8px;\">" + esc(title) + "</div>"
                + "<div style=\"padding-left:12px;\">";
    }

    private String kvRow(String key, String value) {
        return "<div style=\"display:flex;justify-content:space-between;padding:2px 0;\">"
                + "<span style=\"color:" + GRAY + ";\">" + esc(key) + "</span>"
                + "<span style=\"font-family:ui-monospace,Consolas,monospace;\">" + esc(value) + "</span></div>";
    }

    private String money(Double v) {
        return v == null ? "—" : String.format("%.2f 元", v);
    }

    private String pct(Double v) {
        return v == null ? "—" : String.format("%+.2f%%", v);
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static String str(Object v) {
        return v == null ? "—" : String.valueOf(v);
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
