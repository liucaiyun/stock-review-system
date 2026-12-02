package com.yan.stockreview.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 每日复盘报告。
 *
 * <p>每天收盘后生成一条，记录当日的完整状态切片：净值、当日盈亏、成交笔数、
 * 决策次数与「不操作」次数、持仓变化、与沪深300 的对比。
 *
 * <p>报告只写一次、之后不再变（除了被重新生成覆盖同一天），
 * 这样「昨天的报告」永远等于昨天的结论，不会因为后来改了策略就悄悄变了口径。
 */
@Entity
@Table(name = "sim_report",
        uniqueConstraints = @UniqueConstraint(name = "uk_sim_report_account_date", columnNames = {"accountId", "reportDate"}),
        indexes = @Index(name = "idx_sim_report_account", columnList = "accountId"))
public class SimReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long accountId;

    @Column(nullable = false)
    private LocalDate reportDate;

    /** 当日总资产（现金 + 持仓市值） */
    private Double totalAsset;

    private Double cash;

    private Double positionValue;

    /** 当日盈亏（金额） */
    private Double dayPnl;

    /** 当日盈亏（%） */
    private Double dayPnlPct;

    /** 累计收益率（%，相对初始本金） */
    private Double totalReturnPct;

    /** 当日买入笔数 / 卖出笔数 */
    private Integer buyCount;
    private Integer sellCount;

    /** 当日决策总次数（含 HOLD） */
    private Integer decisionCount;

    /** 其中「不操作」次数 */
    private Integer holdCount;

    /** 当轮被拦截的次数（资金不足、涨跌停等） */
    private Integer rejectCount;

    /** 当日手续费合计 */
    private Double totalFee;

    /** 当日已实现盈亏 */
    private Double realizedPnl;

    /** 持仓只数 */
    private Integer positionCount;

    /** 当日沪深300 涨跌幅（%） */
    private Double benchmarkPct;

    /** 当日相对沪深300 的超额（%） */
    private Double excessPct;

    /**
     * 积存金报告专用：生成时的上海金参考价（元/克）。
     *
     * <p>为什么存价格而不是直接存涨跌幅：行情源（新浪 gds_AUTD）没有可靠的「昨收」字段，
     * 与其猜解析位，不如把自己的收盘价记下来，下一个报告日拿它算涨跌——口径可对账。
     */
    private Double goldPrice;

    /** 市场环境一句话 */
    @Column(length = 300)
    private String marketNote;

    /** 正文（Markdown 风格纯文本，便于前端直接渲染段落） */
    @Lob
    @Column(length = 8000)
    private String summary;

    /** 明日观察要点 */
    @Lob
    @Column(length = 4000)
    private String outlook;

    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getAccountId() { return accountId; }
    public void setAccountId(Long accountId) { this.accountId = accountId; }
    public LocalDate getReportDate() { return reportDate; }
    public void setReportDate(LocalDate reportDate) { this.reportDate = reportDate; }
    public Double getTotalAsset() { return totalAsset; }
    public void setTotalAsset(Double totalAsset) { this.totalAsset = totalAsset; }
    public Double getCash() { return cash; }
    public void setCash(Double cash) { this.cash = cash; }
    public Double getPositionValue() { return positionValue; }
    public void setPositionValue(Double positionValue) { this.positionValue = positionValue; }
    public Double getDayPnl() { return dayPnl; }
    public void setDayPnl(Double dayPnl) { this.dayPnl = dayPnl; }
    public Double getDayPnlPct() { return dayPnlPct; }
    public void setDayPnlPct(Double dayPnlPct) { this.dayPnlPct = dayPnlPct; }
    public Double getTotalReturnPct() { return totalReturnPct; }
    public void setTotalReturnPct(Double totalReturnPct) { this.totalReturnPct = totalReturnPct; }
    public Integer getBuyCount() { return buyCount; }
    public void setBuyCount(Integer buyCount) { this.buyCount = buyCount; }
    public Integer getSellCount() { return sellCount; }
    public void setSellCount(Integer sellCount) { this.sellCount = sellCount; }
    public Integer getDecisionCount() { return decisionCount; }
    public void setDecisionCount(Integer decisionCount) { this.decisionCount = decisionCount; }
    public Integer getHoldCount() { return holdCount; }
    public void setHoldCount(Integer holdCount) { this.holdCount = holdCount; }
    public Integer getRejectCount() { return rejectCount; }
    public void setRejectCount(Integer rejectCount) { this.rejectCount = rejectCount; }
    public Double getTotalFee() { return totalFee; }
    public void setTotalFee(Double totalFee) { this.totalFee = totalFee; }
    public Double getRealizedPnl() { return realizedPnl; }
    public void setRealizedPnl(Double realizedPnl) { this.realizedPnl = realizedPnl; }
    public Integer getPositionCount() { return positionCount; }
    public void setPositionCount(Integer positionCount) { this.positionCount = positionCount; }
    public Double getBenchmarkPct() { return benchmarkPct; }
    public void setBenchmarkPct(Double benchmarkPct) { this.benchmarkPct = benchmarkPct; }
    public Double getExcessPct() { return excessPct; }
    public void setExcessPct(Double excessPct) { this.excessPct = excessPct; }
    public String getMarketNote() { return marketNote; }
    public void setMarketNote(String marketNote) { this.marketNote = marketNote; }
    public Double getGoldPrice() { return goldPrice; }
    public void setGoldPrice(Double goldPrice) { this.goldPrice = goldPrice; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public String getOutlook() { return outlook; }
    public void setOutlook(String outlook) { this.outlook = outlook; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
