package com.yan.stockreview.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.LocalDate;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;

/**
 * 每日信号快照（一只股票一行）。
 *
 * <p>为什么要落库：策略信号是「当场算、当场看」的，明天再算就把今天的覆盖了。
 * 没有快照就没法回答「上个月这套打法在实盘自选上到底有没有效」——
 * 回测是模拟成交，而实盘信号日志是<b>真实按当时能看到的数据</b>做的判断，
 * 两者对照才能区分「策略不行」和「回测过拟合」。
 *
 * <p>唯一键（交易日 + 股票 + 策略集签名）保证同一天重复刷新只更新不重复插入，
 * 可以放心每天多次调用。
 */
@Entity
@Table(name = "signal_snapshot",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_signal_snap", columnNames = {"trade_date", "code", "strategy_set"}),
        indexes = {
                @Index(name = "idx_signal_snap_date", columnList = "trade_date"),
                @Index(name = "idx_signal_snap_code", columnList = "code")
        })
public class SignalSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** K 线所属交易日（注意不是「计算时间」；周末算出来的也是上一交易日） */
    @Column(name = "trade_date", nullable = false)
    private LocalDate tradeDate;

    @Column(nullable = false, length = 16)
    private String code;

    @Column(length = 64)
    private String name;

    /** 策略集签名，默认 default；换策略组合时分表统计 */
    @Column(name = "strategy_set", nullable = false, length = 32)
    private String strategySet = "default";

    /** 当日收盘价 */
    private Double close;

    /** 当日涨跌幅 % */
    private Double pctChange;

    /** 买信号个数 */
    private Integer buyCount = 0;

    /** 卖信号个数 */
    private Integer sellCount = 0;

    /** 综合结论：BUY / SELL / BUY_WEAK / SELL_WEAK / HOLD */
    @Column(length = 16)
    private String consensus;

    /** 触发的策略名（逗号分隔，便于人工核对到底是谁在喊） */
    @Column(length = 500)
    private String hitStrategies;

    /** 是否分歧日（振幅大、实体小），分歧日纪律不建仓 */
    private Boolean divergence = false;

    /** 当时距纪律线的百分比（正数 = 还在线上，负数 = 已破线） */
    private Double distStopPct;

    /** 20 日涨跌幅，用于事后分组看「强势股信号是否更准」 */
    private Double pct20;

    /**
     * 做出判断的日期（本地日）。
     *
     * <p>为什么它必须和 {@link #tradeDate} 分开：日 K 可能来自磁盘旧缓存，
     * 于是「11-11 晚上算出、用的是 11-09 那根 K 线」。如果只记 tradeDate=11-09，
     * 事后核对时就会拿 11-10 的涨跌去验证一个 11-11 才做出的判断——那是<b>前视偏差</b>，
     * 会让信号看起来比实际准。统计时要求 {@code captureDate <= tradeDate} 才纳入。
     */
    private LocalDate captureDate;

    /**
     * 行情滞后自然日数 = captureDate − tradeDate。
     * 0 表示用的是当天数据；&gt;0 说明读到了旧缓存，这条判断的可信度要打折。
     */
    private Integer lagDays;

    /** 记录时间：同一天多次刷新会更新它，可以看当天最后一次判断在几点 */
    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public LocalDate getTradeDate() { return tradeDate; }
    public void setTradeDate(LocalDate tradeDate) { this.tradeDate = tradeDate; }

    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getStrategySet() { return strategySet; }
    public void setStrategySet(String strategySet) { this.strategySet = strategySet; }

    public Double getClose() { return close; }
    public void setClose(Double close) { this.close = close; }

    public Double getPctChange() { return pctChange; }
    public void setPctChange(Double pctChange) { this.pctChange = pctChange; }

    public Integer getBuyCount() { return buyCount; }
    public void setBuyCount(Integer buyCount) { this.buyCount = buyCount; }

    public Integer getSellCount() { return sellCount; }
    public void setSellCount(Integer sellCount) { this.sellCount = sellCount; }

    public String getConsensus() { return consensus; }
    public void setConsensus(String consensus) { this.consensus = consensus; }

    public String getHitStrategies() { return hitStrategies; }
    public void setHitStrategies(String hitStrategies) { this.hitStrategies = hitStrategies; }

    public Boolean getDivergence() { return divergence; }
    public void setDivergence(Boolean divergence) { this.divergence = divergence; }

    public Double getDistStopPct() { return distStopPct; }
    public void setDistStopPct(Double distStopPct) { this.distStopPct = distStopPct; }

    public Double getPct20() { return pct20; }
    public void setPct20(Double pct20) { this.pct20 = pct20; }

    public LocalDate getCaptureDate() { return captureDate; }
    public void setCaptureDate(LocalDate captureDate) { this.captureDate = captureDate; }

    public Integer getLagDays() { return lagDays; }
    public void setLagDays(Integer lagDays) { this.lagDays = lagDays; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
