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
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一次决策记录。
 *
 * <p><b>「不操作」也要留痕</b>，这是这套系统最重要的一条设计。
 * 只记成交的系统会给人一种「AI 天天在交易」的错觉；把每次「评估了但决定不动」都记下来，
 * 才能看出这套策略的真实节奏——大部分时间本来就该空仓或持有不动。
 *
 * <p>{@code action} 取值：BUY / SELL / HOLD / SKIP。
 * SKIP 表示这一轮连评估都没做（非交易时段、行情拉不到、候选池为空），
 * HOLD 表示评估过了、结论是不动。两者分开，才不会把「没跑」算成「判断不动」。
 */
@Entity
@Table(name = "sim_decision", indexes = {
        @Index(name = "idx_sim_dec_account_time", columnList = "accountId,decideTime"),
        @Index(name = "idx_sim_dec_account_date", columnList = "accountId,tradeDate")
})
public class SimDecision {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long accountId;

    private LocalDate tradeDate;

    private LocalDateTime decideTime;

    /**
     * 本轮触发方式：SCHEDULED / MANUAL
     *
     * <p>列名<b>必须</b>显式写成 {@code trigger_type}，不能沿用字段名 {@code trigger}：
     * {@code TRIGGER} 是 MySQL 的保留字，Hibernate 默认生成的 DDL 不会给它加反引号，
     * 于是建表语句在 MySQL 上直接语法错误（H2 不报错，所以只测 H2 发现不了）。
     * 报错长这样：You have an error in your SQL syntax near 'trigger varchar(16)...'
     */
    @Column(name = "trigger_type", length = 16)
    private String trigger;

    /** AI / RULE / MIXED */
    @Column(length = 16)
    private String engine;

    /** BUY / SELL / HOLD / SKIP */
    @Column(nullable = false, length = 8)
    private String action;

    @Column(length = 16)
    private String code;

    @Column(length = 64)
    private String name;

    private Double price;

    private Double shares;

    /** 决策时的可用现金 */
    private Double cashBefore;

    /** 决策依据的简述（策略共振数 / 关键指标） */
    @Column(length = 500)
    private String basis;

    /** 完整理由（AI 给出的解释，或规则拼出的说明） */
    @Lob
    @Column(length = 4000)
    private String reason;

    /** AI 原始返回，便于事后复盘模型判断是否稳定 */
    @Lob
    @Column(length = 4000)
    private String aiRaw;

    /** 是否真的产生了订单 */
    private Boolean executed;

    /** 被拦截的原因（资金不足、涨跌停、T+1、停牌等） */
    @Column(length = 300)
    private String rejectReason;

    private Long orderId;

    /** 本轮扫描了多少只候选 */
    private Integer scannedCount;

    /** 本轮用掉多少毫秒 */
    private Long elapsedMs;

    @PrePersist
    public void prePersist() {
        if (decideTime == null) {
            decideTime = LocalDateTime.now();
        }
        if (tradeDate == null) {
            tradeDate = decideTime.toLocalDate();
        }
        if (executed == null) {
            executed = false;
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getAccountId() { return accountId; }
    public void setAccountId(Long accountId) { this.accountId = accountId; }
    public LocalDate getTradeDate() { return tradeDate; }
    public void setTradeDate(LocalDate tradeDate) { this.tradeDate = tradeDate; }
    public LocalDateTime getDecideTime() { return decideTime; }
    public void setDecideTime(LocalDateTime decideTime) { this.decideTime = decideTime; }
    public String getTrigger() { return trigger; }
    public void setTrigger(String trigger) { this.trigger = trigger; }
    public String getEngine() { return engine; }
    public void setEngine(String engine) { this.engine = engine; }
    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Double getPrice() { return price; }
    public void setPrice(Double price) { this.price = price; }
    public Double getShares() { return shares; }
    public void setShares(Double shares) { this.shares = shares; }
    public Double getCashBefore() { return cashBefore; }
    public void setCashBefore(Double cashBefore) { this.cashBefore = cashBefore; }
    public String getBasis() { return basis; }
    public void setBasis(String basis) { this.basis = basis; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public String getAiRaw() { return aiRaw; }
    public void setAiRaw(String aiRaw) { this.aiRaw = aiRaw; }
    public Boolean getExecuted() { return executed; }
    public void setExecuted(Boolean executed) { this.executed = executed; }
    public String getRejectReason() { return rejectReason; }
    public void setRejectReason(String rejectReason) { this.rejectReason = rejectReason; }
    public Long getOrderId() { return orderId; }
    public void setOrderId(Long orderId) { this.orderId = orderId; }
    public Integer getScannedCount() { return scannedCount; }
    public void setScannedCount(Integer scannedCount) { this.scannedCount = scannedCount; }
    public Long getElapsedMs() { return elapsedMs; }
    public void setElapsedMs(Long elapsedMs) { this.elapsedMs = elapsedMs; }
}
