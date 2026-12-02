package com.yan.stockreview.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimOrder;
import org.junit.jupiter.api.Test;

/**
 * 成交通知邮件里的「为什么买/卖」。
 *
 * <p>这条信息比成交价更容易被写错口径：把手工操作说成 AI 判断、把规则信号说成
 * AI 的理由，都会让人复盘时得出错误结论。三种来源必须分开标注：
 * AI 判断 / 规则信号 / 手工理由。
 */
class TradeMailReasonTest {

    private SimOrder order(String direction, Long decisionId, String note) {
        SimOrder o = new SimOrder();
        o.setCode("600519");
        o.setName("贵州茅台");
        o.setDirection(direction);
        o.setShares(100.0);
        o.setFillPrice(1500.0);
        o.setAmount(150000.0);
        o.setDecisionId(decisionId);
        o.setNote(note);
        return o;
    }

    private SimDecision decision(String engine, String reason, String basis) {
        SimDecision d = new SimDecision();
        d.setEngine(engine);
        d.setAction("BUY");
        d.setReason(reason);
        d.setBasis(basis);
        return d;
    }

    @Test
    void aiDecisionShowsAiReasonAndRuleBasis() {
        String line = AlertMailJob.reasonLine(
                order("BUY", 9L, null),
                decision("AI", "放量突破关键压力位，但估值偏高，只做小仓位试探",
                        "3零件共振（双均线/MACD/量价）+ 趋势门通过｜选池评分 77.9"));
        assertTrue(line.startsWith("依据（AI 判断）："), line);
        assertTrue(line.contains("小仓位试探"));
        assertTrue(line.contains("规则面") || line.contains("｜3零件共振"), "AI 理由之外要能看到规则面：" + line);
    }

    @Test
    void ruleDecisionUsesBasisWhenReasonIsEmpty() {
        String line = AlertMailJob.reasonLine(
                order("SELL", 10L, null),
                decision("RULE", null, "持仓风控"));
        assertEquals("依据（规则信号）：持仓风控", line);
    }

    @Test
    void manualOrderUsesUserNoteAsReason() {
        String line = AlertMailJob.reasonLine(order("BUY", null, "回踩 MA20 加仓"), null);
        assertEquals("理由（手工）：回踩 MA20 加仓", line);
    }

    @Test
    void defaultManualNoteIsNotAReason() {
        assertNull(AlertMailJob.reasonLine(order("BUY", null, "手工下单"), null));
        assertNull(AlertMailJob.reasonLine(order("BUY", null, "  "), null));
        assertNull(AlertMailJob.reasonLine(order("BUY", null, null), null));
    }

    @Test
    void longReasonIsTruncatedSoTheMailStaysReadable() {
        String longReason = "很长的理由".repeat(60);
        String line = AlertMailJob.reasonLine(
                order("BUY", 11L, null), decision("AI", longReason, null));
        assertTrue(line.endsWith("…"), "超长理由要截断并加省略号");
        assertTrue(line.length() < 200, "单行不能太长：" + line.length());
    }

    @Test
    void goldTradeAppendsHandwrittenReasonOnly() {
        assertEquals("，理由：定投加仓", GoldAlertMailJob.reason(order("BUY", null, "定投加仓")));
        assertEquals("", GoldAlertMailJob.reason(order("BUY", null, "手工下单")));
        assertEquals("", GoldAlertMailJob.reason(order("BUY", null, null)));
        // 换行会破坏邮件排版，压成空格
        assertEquals("，理由：逢跌 补仓", GoldAlertMailJob.reason(order("BUY", null, "逢跌\n补仓")));
    }

    private SimOrder withSnapshot(double cashAfter, double totalAsset, double codeValue,
                                  double codePct, double positionPct) {
        SimOrder o = order("BUY", null, null);
        o.setCashAfter(cashAfter);
        o.setTotalAssetAfter(totalAsset);
        o.setCodeValueAfter(codeValue);
        o.setCodePctAfter(codePct);
        o.setPositionPctAfter(positionPct);
        return o;
    }

    @Test
    void positionLineShowsCodeWeightPositionAndCash() {
        SimOrder o = withSnapshot(68000, 100000, 15000, 15.0, 32.0);
        String line = AlertMailJob.positionLine(o);
        assertTrue(line.startsWith("成交后："), line);
        assertTrue(line.contains("600519 市值 15000.00 元，占总资产 15.0%"), line);
        assertTrue(line.contains("账户总仓位 32.0%"), line);
        assertTrue(line.contains("可用现金 68000.00 元"), line);
        assertTrue(line.contains("现金占总资产 68.0%"), line);
    }

    @Test
    void positionLineSaysClearedWhenCodeValueIsZero() {
        String line = AlertMailJob.positionLine(withSnapshot(100000, 100000, 0, 0, 0));
        assertTrue(line.contains("600519 已清仓"), line);
        assertTrue(line.contains("账户总仓位 0.0%"), line);
    }

    @Test
    void positionLineIsSkippedForOrdersWithoutSnapshot() {
        // 本次改动之前的历史订单没有快照，宁可不显示，也不能按现价编一个「当时」
        assertNull(AlertMailJob.positionLine(order("BUY", null, null)));
    }

    @Test
    void goldPositionLineUsesGoldMarketValue() {
        SimOrder o = withSnapshot(99214.87, 100000, 785.13, 0.79, 0.79);
        String line = GoldAlertMailJob.positionLine(o);
        assertTrue(line.contains("黄金市值 785.13 元，占总资产 0.79%"), line);
        assertTrue(line.contains("可用现金 99214.87 元"), line);
        assertNull(GoldAlertMailJob.positionLine(order("BUY", null, null)));
    }
}
