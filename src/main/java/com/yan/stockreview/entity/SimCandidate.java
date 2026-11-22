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
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 候选池成员：每天筛一次，当天所有决策复用。
 *
 * <p>为什么要单独一张表而不是每次现算：全 A 近 6000 只，若每 30 分钟全量拉 K 线跑策略，
 * 一轮就是几千个 HTTP 请求，行情源会掐断、机器也扛不住。
 * 正确做法是「低频筛池 + 高频在池内决策」：
 * 盘前按基本面与龙头地位筛出 30~80 只，盘中每 30 分钟只在这几十只里跑策略。
 *
 * <p>选中理由逐项记录下来（{@code selectReason}），这样第二天回头看
 * 「为什么当时觉得它是龙头」时有据可查，而不是只剩一个代码。
 */
@Entity
@Table(name = "sim_candidate",
        uniqueConstraints = @UniqueConstraint(name = "uk_sim_cand_account_date_code",
                columnNames = {"accountId", "poolDate", "code"}),
        indexes = @Index(name = "idx_sim_cand_account_date", columnList = "accountId,poolDate"))
public class SimCandidate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long accountId;

    @Column(nullable = false)
    private LocalDate poolDate;

    @Column(nullable = false, length = 16)
    private String code;

    @Column(length = 64)
    private String name;

    @Column(length = 8)
    private String market;

    @Column(length = 16)
    private String secid;

    /** 所属行业（东财一级/二级） */
    @Column(length = 64)
    private String industry;

    /** 总市值（元） */
    private Double totalMarketCap;

    /** 流通市值（元） */
    private Double floatMarketCap;

    /** 市盈率 TTM */
    private Double pe;

    /** 市净率 */
    private Double pb;

    /** ROE（%） */
    private Double roe;

    /** 净利润（元） */
    private Double netProfit;

    /** 净利润同比（%） */
    private Double profitGrowth;

    /** 当日成交额（元），用于流动性门槛 */
    private Double amount;

    /** 行业内市值排名（1 = 该行业最大） */
    private Integer industryRank;

    /** 同行业入选数量，用于判断是否「一行业多票」 */
    private Integer industryPeerCount;

    /** 综合评分（0~100，越高越优先） */
    private Double score;

    /** 入选理由，分项用 ; 分隔 */
    @Column(length = 500)
    private String selectReason;

    /** 是否被 AI/策略实际关注过 */
    private Boolean evaluated;

    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
        if (evaluated == null) {
            evaluated = false;
        }
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getAccountId() { return accountId; }
    public void setAccountId(Long accountId) { this.accountId = accountId; }
    public LocalDate getPoolDate() { return poolDate; }
    public void setPoolDate(LocalDate poolDate) { this.poolDate = poolDate; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getMarket() { return market; }
    public void setMarket(String market) { this.market = market; }
    public String getSecid() { return secid; }
    public void setSecid(String secid) { this.secid = secid; }
    public String getIndustry() { return industry; }
    public void setIndustry(String industry) { this.industry = industry; }
    public Double getTotalMarketCap() { return totalMarketCap; }
    public void setTotalMarketCap(Double totalMarketCap) { this.totalMarketCap = totalMarketCap; }
    public Double getFloatMarketCap() { return floatMarketCap; }
    public void setFloatMarketCap(Double floatMarketCap) { this.floatMarketCap = floatMarketCap; }
    public Double getPe() { return pe; }
    public void setPe(Double pe) { this.pe = pe; }
    public Double getPb() { return pb; }
    public void setPb(Double pb) { this.pb = pb; }
    public Double getRoe() { return roe; }
    public void setRoe(Double roe) { this.roe = roe; }
    public Double getNetProfit() { return netProfit; }
    public void setNetProfit(Double netProfit) { this.netProfit = netProfit; }
    public Double getProfitGrowth() { return profitGrowth; }
    public void setProfitGrowth(Double profitGrowth) { this.profitGrowth = profitGrowth; }
    public Double getAmount() { return amount; }
    public void setAmount(Double amount) { this.amount = amount; }
    public Integer getIndustryRank() { return industryRank; }
    public void setIndustryRank(Integer industryRank) { this.industryRank = industryRank; }
    public Integer getIndustryPeerCount() { return industryPeerCount; }
    public void setIndustryPeerCount(Integer industryPeerCount) { this.industryPeerCount = industryPeerCount; }
    public Double getScore() { return score; }
    public void setScore(Double score) { this.score = score; }
    public String getSelectReason() { return selectReason; }
    public void setSelectReason(String selectReason) { this.selectReason = selectReason; }
    public Boolean getEvaluated() { return evaluated; }
    public void setEvaluated(Boolean evaluated) { this.evaluated = evaluated; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
