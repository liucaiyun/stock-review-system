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
import java.time.LocalDateTime;

/**
 * 模拟盘订单（成交明细）。
 *
 * <p>这里把每一分钱都拆开记：成交金额、佣金、印花税、过户费、滑点成本、税费合计、净现金流。
 * 这样「赚了还是亏了」不靠一个笼统的盈亏数字，而能逐项对账——
 * 手续费的影响在小资金上非常显眼（10 万本金一年换手 20 次，光成本就吃掉 4%）。
 *
 * <p>{@code decisionId} 关联触发这笔交易的决策记录；手工下单时为 null。
 */
@Entity
@Table(name = "sim_order", indexes = {
        @Index(name = "idx_sim_order_account_time", columnList = "accountId,tradeDate"),
        @Index(name = "idx_sim_order_account_code", columnList = "accountId,code")
})
public class SimOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long accountId;

    @Column(nullable = false, length = 16)
    private String code;

    @Column(length = 64)
    private String name;

    /** BUY / SELL */
    @Column(nullable = false, length = 8)
    private String direction;

    /** 委托价（决策时看到的价） */
    private Double orderPrice;

    /** 实际成交价（已含滑点） */
    private Double fillPrice;

    private Double shares;

    /** 成交金额 = fillPrice × shares */
    private Double amount;

    /** 佣金（万 2.5，最低 5 元） */
    private Double commission;

    /** 印花税（仅卖出 0.05%） */
    private Double stampTax;

    /** 过户费（双边 0.001%） */
    private Double transferFee;

    /** 滑点造成的金额损失（信息项，已体现在 fillPrice 里，不重复扣） */
    private Double slippageCost;

    /** 税费合计 = 佣金 + 印花税 + 过户费 */
    private Double totalFee;

    /** 现金净变动：买入为负（含费用），卖出为正（已扣费用） */
    private Double netCashFlow;

    /** 本笔卖出的已实现盈亏（含全部费用），买入为 null 或 0 */
    private Double realizedPnl;

    /**
     * 成交后的仓位快照。
     *
     * <p>为什么要把这些数字<b>存在订单上</b>，而不是发邮件时再算：邮件可能延迟半小时才发，
     * 期间又成交了别的单，事后算出来的「仓位」已经不是这笔交易当时的处境。
     * 复盘要问的是「我买它的时候，它已经占了我多少钱」，只有当时的快照能回答。
     *
     * <p>老订单这些字段为 null，邮件里不显示这一段——不补算，免得给出一个假的「当时」。
     */
    /** 成交后账户可用现金 */
    private Double cashAfter;

    /** 成交后总资产（现金 + 持仓市值） */
    private Double totalAssetAfter;

    /** 成交后该标的市值 */
    private Double codeValueAfter;

    /** 成交后该标的市值占总资产（%） */
    private Double codePctAfter;

    /** 成交后全部持仓市值占总资产（%） */
    private Double positionPctAfter;

    private LocalDate tradeDate;

    private LocalDateTime tradeTime;

    /** AI / RULE / MANUAL */
    @Column(length = 16)
    private String source;

    /** 关联的决策记录 id */
    private Long decisionId;

    @Column(length = 500)
    private String note;

    @PrePersist
    public void prePersist() {
        if (tradeTime == null) {
            tradeTime = LocalDateTime.now();
        }
        if (tradeDate == null) {
            tradeDate = tradeTime.toLocalDate();
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getAccountId() { return accountId; }
    public void setAccountId(Long accountId) { this.accountId = accountId; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDirection() { return direction; }
    public void setDirection(String direction) { this.direction = direction; }
    public Double getOrderPrice() { return orderPrice; }
    public void setOrderPrice(Double orderPrice) { this.orderPrice = orderPrice; }
    public Double getFillPrice() { return fillPrice; }
    public void setFillPrice(Double fillPrice) { this.fillPrice = fillPrice; }
    public Double getShares() { return shares; }
    public void setShares(Double shares) { this.shares = shares; }
    public Double getAmount() { return amount; }
    public void setAmount(Double amount) { this.amount = amount; }
    public Double getCommission() { return commission; }
    public void setCommission(Double commission) { this.commission = commission; }
    public Double getStampTax() { return stampTax; }
    public void setStampTax(Double stampTax) { this.stampTax = stampTax; }
    public Double getTransferFee() { return transferFee; }
    public void setTransferFee(Double transferFee) { this.transferFee = transferFee; }
    public Double getSlippageCost() { return slippageCost; }
    public void setSlippageCost(Double slippageCost) { this.slippageCost = slippageCost; }
    public Double getTotalFee() { return totalFee; }
    public void setTotalFee(Double totalFee) { this.totalFee = totalFee; }
    public Double getNetCashFlow() { return netCashFlow; }
    public void setNetCashFlow(Double netCashFlow) { this.netCashFlow = netCashFlow; }
    public Double getRealizedPnl() { return realizedPnl; }
    public void setRealizedPnl(Double realizedPnl) { this.realizedPnl = realizedPnl; }
    public Double getCashAfter() { return cashAfter; }
    public void setCashAfter(Double cashAfter) { this.cashAfter = cashAfter; }
    public Double getTotalAssetAfter() { return totalAssetAfter; }
    public void setTotalAssetAfter(Double totalAssetAfter) { this.totalAssetAfter = totalAssetAfter; }
    public Double getCodeValueAfter() { return codeValueAfter; }
    public void setCodeValueAfter(Double codeValueAfter) { this.codeValueAfter = codeValueAfter; }
    public Double getCodePctAfter() { return codePctAfter; }
    public void setCodePctAfter(Double codePctAfter) { this.codePctAfter = codePctAfter; }
    public Double getPositionPctAfter() { return positionPctAfter; }
    public void setPositionPctAfter(Double positionPctAfter) { this.positionPctAfter = positionPctAfter; }
    public LocalDate getTradeDate() { return tradeDate; }
    public void setTradeDate(LocalDate tradeDate) { this.tradeDate = tradeDate; }
    public LocalDateTime getTradeTime() { return tradeTime; }
    public void setTradeTime(LocalDateTime tradeTime) { this.tradeTime = tradeTime; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public Long getDecisionId() { return decisionId; }
    public void setDecisionId(Long decisionId) { this.decisionId = decisionId; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
}
