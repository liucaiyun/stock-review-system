package com.yan.stockreview.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 模拟盘持仓。
 *
 * <p>{@code shares} 是总持仓，{@code availableShares} 是「今天能卖的数量」。
 * A 股 T+1：当日买入的股数当天不能卖，所以买入只加 {@code shares}，
 * 次日开盘结算时才把 {@code shares} 同步到 {@code availableShares}。
 * 这两个字段分开存，是这套模拟盘能不能守住 T+1 纪律的唯一依据。
 *
 * <p>{@code costAmount} 是含费用的总成本（佣金/过户费都算进去），
 * 这样 {@code 卖出净收入 - costAmount} 才是真实盈亏，不会把手续费漏掉。
 */
@Entity
@Table(name = "sim_position",
        uniqueConstraints = @UniqueConstraint(name = "uk_sim_pos_account_code", columnNames = {"accountId", "code"}),
        indexes = @Index(name = "idx_sim_pos_account", columnList = "accountId"))
public class SimPosition {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Version
    private Long version;

    @Column(nullable = false)
    private Long accountId;

    @Column(nullable = false, length = 16)
    private String code;

    @Column(length = 64)
    private String name;

    @Column(length = 8)
    private String market;

    @Column(length = 16)
    private String secid;

    /** 总持仓股数 */
    private Double shares;

    /** 可卖股数（T+1 结算后 = shares） */
    private Double availableShares;

    /** 含费用的总成本金额 */
    private Double costAmount;

    /** 成本单价 = costAmount / shares */
    private Double costPrice;

    /** 建仓日 */
    private LocalDate openDate;

    /** 最近一次买入日（判定 T+1 锁定的参考） */
    private LocalDate lastBuyDate;

    /** 纪律止损价（建仓时按 -8% 或 ATR 口径写入） */
    private Double stopPrice;

    /** 持仓期间最高价，用于跟踪止盈/回撤观察 */
    private Double highestPrice;

    /** 行业（选池时带上，用于集中度提示） */
    @Column(length = 64)
    private String industry;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
        if (availableShares == null) {
            availableShares = 0.0;
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
    public Long getAccountId() { return accountId; }
    public void setAccountId(Long accountId) { this.accountId = accountId; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getMarket() { return market; }
    public void setMarket(String market) { this.market = market; }
    public String getSecid() { return secid; }
    public void setSecid(String secid) { this.secid = secid; }
    public Double getShares() { return shares; }
    public void setShares(Double shares) { this.shares = shares; }
    public Double getAvailableShares() { return availableShares; }
    public void setAvailableShares(Double availableShares) { this.availableShares = availableShares; }
    public Double getCostAmount() { return costAmount; }
    public void setCostAmount(Double costAmount) { this.costAmount = costAmount; }
    public Double getCostPrice() { return costPrice; }
    public void setCostPrice(Double costPrice) { this.costPrice = costPrice; }
    public LocalDate getOpenDate() { return openDate; }
    public void setOpenDate(LocalDate openDate) { this.openDate = openDate; }
    public LocalDate getLastBuyDate() { return lastBuyDate; }
    public void setLastBuyDate(LocalDate lastBuyDate) { this.lastBuyDate = lastBuyDate; }
    public Double getStopPrice() { return stopPrice; }
    public void setStopPrice(Double stopPrice) { this.stopPrice = stopPrice; }
    public Double getHighestPrice() { return highestPrice; }
    public void setHighestPrice(Double highestPrice) { this.highestPrice = highestPrice; }
    public String getIndustry() { return industry; }
    public void setIndustry(String industry) { this.industry = industry; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
