package com.yan.stockreview.sim;

import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimCandidate;
import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimCandidateRepository;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.repository.SimReportRepository;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 模拟盘维护操作。
 *
 * <p>重置逻辑放在服务层而不是控制器，是因为 deleteAll 需要 {@code @Transactional}：
 * 控制器上的删除方法如果不在事务里，Hibernate 会报
 * "No EntityManager with actual transaction available"。
 *
 * <p>重置<b>只清 sim_ 开头的表</b>，绝不碰真实持仓（watch_stock）与成交流水（trade_record）。
 * 这是硬边界：模拟盘是实验场，不该有任何机会污染实盘数据。
 */
@Service
public class SimMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(SimMaintenanceService.class);

    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final SimDecisionRepository decisionRepo;
    private final SimCandidateRepository candidateRepo;
    private final SimReportRepository reportRepo;

    public SimMaintenanceService(SimAccountRepository accountRepo,
                                 SimPositionRepository positionRepo,
                                 SimOrderRepository orderRepo,
                                 SimDecisionRepository decisionRepo,
                                 SimCandidateRepository candidateRepo,
                                 SimReportRepository reportRepo) {
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.decisionRepo = decisionRepo;
        this.candidateRepo = candidateRepo;
        this.reportRepo = reportRepo;
    }

    /**
     * 重置账户到初始状态。
     *
     * @return 重置后的初始资金
     */
    @Transactional
    public double reset(Long accountId) {
        List<SimPosition> positions = positionRepo.findByAccountIdOrderByCodeAsc(accountId);
        List<SimOrder> orders = orderRepo.findByAccountIdAndTradeDateGreaterThanEqualOrderByTradeTimeDesc(
                accountId, LocalDate.of(2000, 1, 1));
        // 决策和候选跨很多天，按日期查会漏，直接全量过滤
        List<SimDecision> allDecisions = decisionRepo.findAll().stream()
                .filter(d -> accountId.equals(d.getAccountId())).toList();
        List<SimReport> reports = reportRepo.findByAccountIdOrderByReportDateAsc(accountId);
        List<SimCandidate> candidates = candidateRepo.findAll().stream()
                .filter(c -> accountId.equals(c.getAccountId())).toList();

        candidateRepo.deleteAll(candidates);
        positionRepo.deleteAll(positions);
        orderRepo.deleteAll(orders);
        decisionRepo.deleteAll(allDecisions);
        reportRepo.deleteAll(reports);
        // 立刻 flush：否则后续若有同 key 写入会撞唯一约束
        candidateRepo.flush();

        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在"));
        account.setCash(account.getInitialCapital());
        account.setSettledOn(null);
        accountRepo.save(account);

        log.info("模拟盘已重置 account={} 清空 持仓{} 订单{} 决策{} 报告{} 候选{}",
                accountId, positions.size(), orders.size(), allDecisions.size(), reports.size(), candidates.size());
        return account.getInitialCapital() == null ? 0 : account.getInitialCapital();
    }
}
