package com.yan.stockreview.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 账户净值每日快照：总资金 + 持仓市值 + 现金，用于净值曲线与回撤 */
@Entity
@Table(name = "equity_snapshot")
public class EquitySnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 乐观锁版本号：并发写入保护 */
    @Version
    private Long version;

    @Column(nullable = false, unique = true)
    private LocalDate snapDate;

    /** 账户总资金（含现金），手动录入 */
    @Column(nullable = false)
    private Double totalAsset;

    /** 当日持仓市值（按快照时现价） */
    private Double positionValue;

    /** 现金 = 总资金 - 持仓市值 */
    private Double cash;

    /**
     * 当日出入金：正数 = 入金，负数 = 出金，null/0 = 没有资金进出。
     * 只有记了它，净值曲线才能把「追加/抽走资金」从收益里剔掉，否则入金当天净值会假跳、出金会变成假回撤。
     */
    private Double cashFlow;

    @Column(length = 200)
    private String note;

    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof EquitySnapshot other)) {
            return false;
        }
        return id != null && id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
    public LocalDate getSnapDate() { return snapDate; }
    public void setSnapDate(LocalDate snapDate) { this.snapDate = snapDate; }
    public Double getTotalAsset() { return totalAsset; }
    public void setTotalAsset(Double totalAsset) { this.totalAsset = totalAsset; }
    public Double getPositionValue() { return positionValue; }
    public void setPositionValue(Double positionValue) { this.positionValue = positionValue; }
    public Double getCash() { return cash; }
    public void setCash(Double cash) { this.cash = cash; }
    public Double getCashFlow() { return cashFlow; }
    public void setCashFlow(Double cashFlow) { this.cashFlow = cashFlow; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
