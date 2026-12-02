package com.yan.stockreview.mail;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yan.stockreview.entity.SimReport;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 积存金邮件必须「一眼认得出是积存金」。
 *
 * <p>用户要的是两条分开的提醒：股票一封、积存金一封。如果标题里没有品种前缀，
 * 混在同一个收件箱里就只能点开才知道是哪一边——「分开」就等于没做到。
 */
class GoldMailContentTest {

    private final MailContentBuilder builder = new MailContentBuilder();

    private SimReport goldReport() {
        SimReport r = new SimReport();
        r.setReportDate(LocalDate.of(2026, 12, 1));
        r.setDayPnl(12.5);
        r.setDayPnlPct(0.0125);
        r.setTotalAsset(100012.5);
        r.setCash(90000.0);
        r.setPositionValue(10012.5);
        r.setTotalReturnPct(0.0125);
        r.setBuyCount(1);
        r.setSellCount(0);
        r.setTotalFee(3.2);
        r.setPositionCount(1);
        r.setBenchmarkPct(0.5);
        r.setExcessPct(-0.4875);
        r.setMarketNote("上海金 783.12 元/克，当日 +0.50%");
        r.setOutlook("- 参考金价 783.12 元/克；一买一卖的点差约 0.80%。");
        return r;
    }

    @Test
    void subjectCarriesGoldPrefixAndPriceChange() {
        String subject = builder.goldDailySubject(goldReport());
        assertTrue(subject.startsWith("【积存金】"), "标题必须以「【积存金】」开头：" + subject);
        assertTrue(subject.contains("金价"), "标题要带金价涨跌，便于和股票日报区分：" + subject);
        assertTrue(subject.contains("买1"), "标题要带操作笔数：" + subject);
    }

    @Test
    void dailyHtmlShowsActionAndCost() {
        String html = builder.goldDailyHtml(goldReport(), List.of("买入 5 克 @783.12 元/克，成交额 3915.60 元，点差成本 15.66 元"));
        assertTrue(html.contains("积存金复盘"));
        assertTrue(html.contains("买入 5 克"));
        assertTrue(html.contains("点差合计"));
        assertTrue(html.contains("独立发送"), "页脚要说明这是独立通道");
    }

    @Test
    void tradeHtmlKeepsTitle() {
        String html = builder.goldTradeHtml("【积存金成交】1 笔", List.of("赎回 2 克 @776.88 元/克"));
        assertTrue(html.contains("【积存金成交】1 笔"));
        assertTrue(html.contains("赎回 2 克"));
        assertTrue(html.contains("积存金模拟盘自动发送"));
    }
}
