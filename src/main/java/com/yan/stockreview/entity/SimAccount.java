package com.yan.stockreview.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 模拟盘账户。
 *
 * <p>一个账户 = 一套独立的现金、持仓、订单、决策记录。资金与实盘完全隔离，
 * 只是「假设我按这套纪律操作，10 万会变成多少」的实验场。
 *
 * <p>{@link #kind} 区分股票账户与积存金账户：积存金账户有自己的 10 万本金、
 * 自己的克数持仓与点差成本，不参与选池/决策，也不与股票账户互相挪用资金。
 *
 * <p>密码只存 PBKDF2 派生值 + 随机盐，不存明文：即使是本地单机，也没有理由把口令落成明文。
 */
@Entity
@Table(name = "sim_account")
public class SimAccount {

    /** A 股模拟盘账户（默认） */
    public static final String KIND_STOCK = "STOCK";

    /** 积存金模拟账户：资金、持仓、订单、邮件都与股票账户完全分开 */
    public static final String KIND_GOLD = "GOLD";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String username;

    /**
     * 账户类型：STOCK / GOLD。
     *
     * <p>老数据这一列是 null，一律按 STOCK 处理（{@link #isGold()} 只认 GOLD）。
     */
    @Column(length = 8)
    private String kind;

    /** PBKDF2WithHmacSHA256 派生值（Base64） */
    @Column(nullable = false, length = 200)
    private String passwordHash;

    /** 随机盐（Base64） */
    @Column(nullable = false, length = 100)
    private String salt;

    @Column(length = 64)
    private String displayName;

    /** 初始本金 */
    private Double initialCapital;

    /** 可用现金 */
    private Double cash;

    /** 最近一次 T+1 结算的交易日：结算后当日买入的票才变成可卖 */
    private LocalDate settledOn;

    private LocalDateTime createdAt;
    private LocalDateTime lastLoginAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
        if (cash == null) {
            cash = initialCapital == null ? 100000.0 : initialCapital;
        }
        if (initialCapital == null) {
            initialCapital = cash;
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }

    /** 是否积存金账户 */
    public boolean isGold() { return KIND_GOLD.equals(kind); }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public String getSalt() { return salt; }
    public void setSalt(String salt) { this.salt = salt; }
    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }
    public Double getInitialCapital() { return initialCapital; }
    public void setInitialCapital(Double initialCapital) { this.initialCapital = initialCapital; }
    public Double getCash() { return cash; }
    public void setCash(Double cash) { this.cash = cash; }
    public LocalDate getSettledOn() { return settledOn; }
    public void setSettledOn(LocalDate settledOn) { this.settledOn = settledOn; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getLastLoginAt() { return lastLoginAt; }
    public void setLastLoginAt(LocalDateTime lastLoginAt) { this.lastLoginAt = lastLoginAt; }
}
