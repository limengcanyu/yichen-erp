package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.CostAdjustVoucherPort;
import com.yichen.inventory.dto.RevaluationReconcileView;
import com.yichen.inventory.dto.RevaluationRepairResult;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvCostAdjustMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 成本重估两侧对照与补账（M129，见 {@code docs/revaluation-repair-design.md}）。
 *
 * <p><b>要解决的问题</b>：5002 差异结转闸门报 {@code REVALUATION_VOUCHER_GAP −835.34}，
 * M128 把它归因成「凭证按旧口径多记」。真机逐张核对后<b>推翻了这个结论</b>——
 * 327 张有 5002 行的凭证逐张都等于单应记，缺口全在明细侧：
 * <ol>
 *   <li>71 张「部分出库」单的 {@code realized_diff_amount}（955.1377）只写进了单，<b>没写流水</b>
 *       （{@code adjustOne} 只写 {@code COST_ADJ}，已实现部分没有任何流水载体）；</li>
 *   <li>7 张单<b>一张凭证都没有</b>（127.20）；</li>
 *   <li>1 张单凭证把对方科目记成 5001 而非 5002（{@code CA20261218-006} 7.40）。</li>
 * </ol>
 * 闭合：{@code 835.3377 = 955.1377 − 127.20 + 7.40}。
 *
 * <p><b>为什么补流水而不是改凭证</b>：凭证是对的，改它等于把对的账改错；
 * 缺的是流水这一侧的载体，补上后 {@code flow} 与 {@code voucher} 两侧都等于 7233.7483。
 *
 * <p><b>三条硬口径</b>：
 * <ul>
 *   <li>{@code trans_time} 一律取<b>单据日期</b>，禁用 {@code now()}——否则补的 955 全部落到今天，
 *       12 月报表（按 {@code trans_time < 2027-01-01} 取数）会从「不平」变成「更不平」；</li>
 *   <li>补的流水 {@code biz_id} 取单上的 {@code trans_id}（指向完工入库流水），
 *       与 M89 历史 33 笔完全同形，{@code selectReceiptRevaluationUntil} 等三处口径一行都不用改；</li>
 *   <li>幂等按 {@code biz_no = 重估单号} 判，不按 {@code biz_id}——同一个入库流水上可能挂着多张重估单，
 *       按流水 id 判会把「别的单补过」误判成本单已补（设计 §5 的反向验证用例锁这条）。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CostRevaluationReconcileService {

    private static final String COST_REALIZED = "COST_REALIZED";
    private static final String BIZ_TYPE_MES = "MES_WORK_ORDER";
    private static final String VOUCHER_BIZ_TYPE = "COST_ADJUST";
    private static final String SUBJECT_VARIANCE = "5002";
    /** 金额为 0 一律不产生流水/凭证（AGENTS.md 坑 45）；0.01 与全仓口径一致 */
    private static final BigDecimal EPS = new BigDecimal("0.01");
    /** 缺口清单最多回这么多单号，超出置 truncated（真机 71 张就够长，不能让响应无限长） */
    private static final int MAX_DOC_NOS = 200;

    private final InvCostAdjustMapper adjustMapper;
    private final InvTransactionMapper transactionMapper;
    private final ObjectProvider<CostAdjustVoucherPort> voucherPortProvider;

    // ---------------------------------------------------------------- 对照

    /**
     * 三方对照（只读，不写任何账）。
     *
     * <p>四列并排：单应记（diff + realized）/ 流水已落 / 凭证 5002 净额 / 三类缺口清单。
     * 只列<b>有缺口</b>的单，336 张全灌给前端没人看得完。
     */
    public RevaluationReconcileView reconcile(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.atEndOfMonth();
        List<InvCostAdjust> docs = loadDocs(ym);

        RevaluationReconcileView view = new RevaluationReconcileView();
        view.setPeriod(period);
        view.setFrom(from);
        view.setTo(to);
        view.setDocCount(docs.size());

        BigDecimal inStock = BigDecimal.ZERO;
        BigDecimal realized = BigDecimal.ZERO;
        for (InvCostAdjust d : docs) {
            inStock = inStock.add(nz(d.getDiffAmount()));
            realized = realized.add(nz(d.getRealizedDiffAmount()));
        }
        view.setInStockAmount(inStock);
        view.setRealizedAmount(realized);
        view.setExpectedAmount(inStock.add(realized));

        // 流水侧：与 M127/M128 闸门同一个取数口，保证「对照」和「闸门」说的是同一件事
        view.setFlowAmount(nz(transactionMapper.selectReceiptRevaluationUntil(to.plusDays(1).atStartOfDay())));

        CostAdjustVoucherPort port = voucherPortProvider.getIfAvailable();
        if (port == null) {
            view.setMessage("财务侧凭证出口未启用（单独跑 inventory 模块），无法做凭证侧对照");
            view.setRepairable(false);
            return view;
        }
        Map<String, BigDecimal> netByDocNo = port.subjectNetByBizNo(SUBJECT_VARIANCE, VOUCHER_BIZ_TYPE,
                to.plusDays(1));
        BigDecimal voucherNet = BigDecimal.ZERO;
        for (BigDecimal v : netByDocNo.values()) {
            voucherNet = voucherNet.add(nz(v));
        }
        view.setVoucherAmount(voucherNet);
        Set<String> hasVoucher = new HashSet<>(port.bizNosWithVoucher(VOUCHER_BIZ_TYPE, to.plusDays(1)));

        Set<String> realizedFlowDocNos = realizedFlowDocNos(docs);

        for (InvCostAdjust d : docs) {
            BigDecimal diff = nz(d.getDiffAmount());
            BigDecimal real = nz(d.getRealizedDiffAmount());
            BigDecimal expected = diff.add(real);
            BigDecimal net = netByDocNo.get(d.getDocNo());
            RevaluationReconcileView.GapRow row = newRow(d, diff, real, net);

            // 三类缺口**独立判定**，不 elif：真机 CA20261218-006 既漏了已实现流水、凭证又把
            // 对方科目记成 5001，选一个的写法会漏掉另一类（第一版就漏了，残差 −127.20 才暴露）。
            //
            // 缺口一：已实现却没流水（部分出库单，adjustOne 不写 realized 流水）
            if (diff.signum() != 0 && real.signum() != 0 && !realizedFlowDocNos.contains(d.getDocNo())) {
                row.getGapTypes().add("MISSING_REALIZED_FLOW");
                addToBucket(view.getMissingRealizedFlows(), d.getDocNo(), real);
            }
            // 缺口二：一张凭证都没有（应记为 0 的单不算缺口，0 金额不该出凭证）
            if (!hasVoucher.contains(d.getDocNo())) {
                if (expected.signum() != 0) {
                    row.getGapTypes().add("MISSING_VOUCHER");
                    addToBucket(view.getMissingVouchers(), d.getDocNo(), expected);
                }
            } else {
                // 缺口三：有凭证但 5002 净额与单应记不等（对方科目记到 5001 等）
                BigDecimal gap = expected.subtract(net == null ? BigDecimal.ZERO : net);
                if (gap.abs().compareTo(EPS) > 0) {
                    row.getGapTypes().add("WRONG_COUNTER_SUBJECT");
                    addToBucket(view.getWrongCounterSubject(), d.getDocNo(), gap);
                }
            }
            if (!row.getGapTypes().isEmpty() && view.getRows().size() < MAX_DOC_NOS) {
                row.setGapAmount(row.getInStockAmount().signum() == 0 && row.getRealizedAmount().signum() == 0
                        ? BigDecimal.ZERO
                        : row.getExpectedAmount().subtract(net == null ? BigDecimal.ZERO : net));
                view.getRows().add(row);
            }
        }

        fillBucketLabels(view.getMissingRealizedFlows(), "MISSING_REALIZED_FLOW", "已实现差额漏记流水");
        fillBucketLabels(view.getMissingVouchers(), "MISSING_VOUCHER", "重估单缺凭证");
        fillBucketLabels(view.getWrongCounterSubject(), "WRONG_COUNTER_SUBJECT", "凭证对方科目记错");

        // 两侧各自配平，不要合成一条：流水侧与凭证侧是两本账，混在一起会把「缺凭证」
        // 的金额算进流水侧残差（第一版就是合成的，真机残差 −127.20 正是这么来的）
        BigDecimal flowResidual = view.getExpectedAmount()
                .subtract(view.getFlowAmount())
                .subtract(view.getMissingRealizedFlows().getAmount());
        BigDecimal voucherResidual = view.getExpectedAmount()
                .subtract(view.getVoucherAmount())
                .subtract(view.getMissingVouchers().getAmount())
                .subtract(view.getWrongCounterSubject().getAmount());
        view.setFlowResidual(flowResidual);
        view.setVoucherResidual(voucherResidual);
        view.setIdentityHolds(flowResidual.abs().compareTo(EPS) <= 0
                && voucherResidual.abs().compareTo(EPS) <= 0);

        boolean hasGap = view.getMissingRealizedFlows().getDocCount() > 0
                || view.getMissingVouchers().getDocCount() > 0
                || view.getWrongCounterSubject().getDocCount() > 0;
        view.setRepairable(hasGap && view.isIdentityHolds());
        view.setMessage(pickMessage(view, hasGap));
        return view;
    }

    private String pickMessage(RevaluationReconcileView view, boolean hasGap) {
        if (!view.isIdentityHolds()) {
            return "对照不平（流水侧残差 " + money(view.getFlowResidual())
                    + "、凭证侧残差 " + money(view.getVoucherResidual())
                    + "）：出现了三类缺口之外的新形态（流水/凭证金额被改过、取数口径不一致），"
                    + "补账也补不平，请人工核账";
        }
        if (!hasGap) {
            return "两侧已平：单应记 " + money(view.getExpectedAmount())
                    + " = 流水 " + money(view.getFlowAmount()) + " = 凭证 " + money(view.getVoucherAmount());
        }
        return "可自动补齐：" + view.getMissingRealizedFlows().getDocCount() + " 张漏流水 + "
                + view.getMissingVouchers().getDocCount() + " 张缺凭证 + "
                + view.getWrongCounterSubject().getDocCount() + " 张对方科目错，合计差 "
                + money(view.getMissingRealizedFlows().getAmount()
                        .subtract(view.getMissingVouchers().getAmount())
                        .add(view.getWrongCounterSubject().getAmount()));
    }

    // ---------------------------------------------------------------- 补流水

    /**
     * 给「部分出库」单补 {@code COST_REALIZED} 流水（M129 动作一）。
     *
     * <p>只补 {@code diff ≠ 0 && realized ≠ 0 && 无同单号流水} 的单——「全部出库」那 33 张
     * {@code diff = 0} 早在 {@code adjustFullyRealized} 里写过流水，再补一遍就是双算 752.14。
     */
    @Transactional
    public RevaluationRepairResult repairFlows(String period) {
        YearMonth ym = parsePeriod(period);
        List<InvCostAdjust> docs = loadDocs(ym);
        Set<String> realizedFlowDocNos = realizedFlowDocNos(docs);

        RevaluationRepairResult result = new RevaluationRepairResult();
        result.setPeriod(period);
        BigDecimal total = BigDecimal.ZERO;
        for (InvCostAdjust d : docs) {
            BigDecimal diff = nz(d.getDiffAmount());
            BigDecimal real = nz(d.getRealizedDiffAmount());
            if (diff.signum() == 0 || real.signum() == 0) {
                continue;
            }
            if (realizedFlowDocNos.contains(d.getDocNo())) {
                // 幂等跳过只计数、不进明细：真机 336 张单会让响应灌进 327 条「跳过」，
                // 前端只想看「这次补了什么」，历史已正确的没必要回
                result.setSkipped(result.getSkipped() + 1);
                continue;
            }
            if (real.abs().compareTo(EPS) < 0) {
                result.setSkippedZeroAmount(result.getSkippedZeroAmount() + 1);
                result.getItems().add(item(d.getDocNo(), "FLOW_REALIZED", "SKIPPED_ZERO", real, null,
                        "已实现差额为 0，不落流水"));
                continue;
            }
            InvTransaction flow = new InvTransaction();
            flow.setMaterialId(d.getMaterialId());
            flow.setWarehouseId(d.getWarehouseId());
            flow.setBatchNo(d.getBatchNo());
            flow.setTransType(COST_REALIZED);
            flow.setBizType(BIZ_TYPE_MES);
            // 指向完工入库流水（与 M89 历史 33 笔同形），三处取数口径不用改。
            // 注意：inv_cost_adjust.trans_id 指向的是**本单那笔 COST_ADJ 重估流水**，
            // 不是入库流水；入库流水 id 在它自己的 biz_id 上。直接拿 trans_id 当 biz_id
            // 会让闸门 SQL（biz_id IN 完工入库流水）一笔也取不到——真机补完 flow 仍差 955.14 就是这因。
            flow.setBizId(resolveReceiptFlowId(d));
            // 用重估单号而非工单号：同工单多张重估单时报表能指到具体哪张（也是幂等键）
            flow.setBizNo(d.getDocNo());
            flow.setQuantity(BigDecimal.ZERO);
            flow.setCostAmount(real);
            flow.setBalanceQty(BigDecimal.ZERO);
            flow.setStockStatus(InventoryService.STATUS_UNRESTRICTED);
            // 单据日期，绝不用 now()（否则 12 月报表取不到这笔，缺口从「不平」变「更不平」）
            flow.setTransTime(d.getCreatedTime() == null ? ym.atEndOfMonth().atStartOfDay() : d.getCreatedTime());
            flow.setRemark("M129 补记：部分出库批次的重估已实现差额（重估单 " + d.getDocNo() + "）");
            transactionMapper.insert(flow);

            total = total.add(real);
            result.setRepaired(result.getRepaired() + 1);
            result.getItems().add(item(d.getDocNo(), "FLOW_REALIZED", "CREATED", real, null, null));
        }
        result.setRepairedAmount(total);
        result.setMessage("补记流水 " + result.getRepaired() + " 张（合计 " + money(total) + "），"
                + "跳过 " + result.getSkipped() + " 张已存在、"
                + result.getSkippedZeroAmount() + " 张 0 金额");
        return result;
    }

    // ---------------------------------------------------------------- 补凭证

    /**
     * 补凭证（M129 动作二）：缺凭证的补一张，对方科目记错的补一张订正凭证。
     *
     * <p>订正<b>不删不改原凭证</b>（审计要留痕）。补的凭证沿用 {@code postCostAdjust} 的幂等键（单 id），
     * 订正凭证用 {@code -单 id} 的负 biz_id 避开唯一索引。
     */
    @Transactional
    public RevaluationRepairResult repairVouchers(String period) {
        YearMonth ym = parsePeriod(period);
        List<InvCostAdjust> docs = loadDocs(ym);
        CostAdjustVoucherPort port = voucherPortProvider.getIfAvailable();
        RevaluationRepairResult result = new RevaluationRepairResult();
        result.setPeriod(period);
        if (port == null) {
            result.setMessage("财务侧凭证出口未启用（单独跑 inventory 模块），无法补凭证");
            return result;
        }
        LocalDate to = ym.atEndOfMonth();
        Set<String> hasVoucher = new HashSet<>(port.bizNosWithVoucher(VOUCHER_BIZ_TYPE, to.plusDays(1)));
        Map<String, BigDecimal> netByDocNo = port.subjectNetByBizNo(SUBJECT_VARIANCE, VOUCHER_BIZ_TYPE,
                to.plusDays(1));

        BigDecimal total = BigDecimal.ZERO;
        for (InvCostAdjust d : docs) {
            BigDecimal expected = nz(d.getDiffAmount()).add(nz(d.getRealizedDiffAmount()));
            LocalDate voucherDate = d.getCreatedTime() == null ? to : d.getCreatedTime().toLocalDate();
            try {
                if (!hasVoucher.contains(d.getDocNo())) {
                    if (expected.abs().compareTo(EPS) < 0) {
                        result.setSkippedZeroAmount(result.getSkippedZeroAmount() + 1);
                        result.getItems().add(item(d.getDocNo(), "VOUCHER", "SKIPPED_ZERO", expected, null,
                                "单应记为 0，不需要凭证"));
                        continue;
                    }
                    port.postCostAdjust(new CostAdjustVoucherPort.CostAdjustVoucher(d.getId(), d.getDocNo(),
                            d.getWorkOrderNo(), voucherDate, nz(d.getDiffAmount()), nz(d.getRealizedDiffAmount())));
                    total = total.add(expected);
                    result.setRepaired(result.getRepaired() + 1);
                    result.getItems().add(item(d.getDocNo(), "VOUCHER", "CREATED", expected, null, null));
                    continue;
                }
                BigDecimal net = netByDocNo.get(d.getDocNo());
                BigDecimal gap = expected.subtract(net == null ? BigDecimal.ZERO : net);
                if (gap.abs().compareTo(EPS) <= 0) {
                    result.setSkipped(result.getSkipped() + 1);
                    continue;
                }
                // 对方科目记错：补「借 5002 / 贷 5001」（或反向），原凭证保留
                port.postCounterSubjectFix(d.getId(), d.getDocNo(), gap, voucherDate);
                total = total.add(gap);
                result.setRepaired(result.getRepaired() + 1);
                result.getItems().add(item(d.getDocNo(), "COUNTER_SUBJECT_FIX", "CREATED", gap, null,
                        "原凭证 5002 净额 " + money(net == null ? BigDecimal.ZERO : net)
                                + "，单应记 " + money(expected)));
            } catch (BusinessException e) {
                result.setFailed(result.getFailed() + 1);
                result.getItems().add(item(d.getDocNo(), "VOUCHER", "FAILED", expected, null,
                        e.getMessage()));
            } catch (RuntimeException e) {
                log.warn("M129 补凭证失败 {}: {}", d.getDocNo(), e.toString());
                result.setFailed(result.getFailed() + 1);
                result.getItems().add(item(d.getDocNo(), "VOUCHER", "FAILED", expected, null,
                        e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }
        result.setRepairedAmount(total);
        result.setMessage("补/订正凭证 " + result.getRepaired() + " 张（合计 " + money(total) + "），"
                + "跳过 " + result.getSkipped() + " 张已正确、"
                + result.getSkippedZeroAmount() + " 张 0 金额、失败 " + result.getFailed() + " 张");
        return result;
    }

    // ---------------------------------------------------------------- 内部

    private List<InvCostAdjust> loadDocs(YearMonth ym) {
        LocalDateTime start = ym.atDay(1).atStartOfDay();
        LocalDateTime end = ym.plusMonths(1).atDay(1).atStartOfDay();
        return adjustMapper.selectList(new LambdaQueryWrapper<InvCostAdjust>()
                .likeRight(InvCostAdjust::getDocNo, "CA")
                .ge(InvCostAdjust::getCreatedTime, start)
                .lt(InvCostAdjust::getCreatedTime, end)
                .orderByAsc(InvCostAdjust::getDocNo));
    }

    /** 本期单里「已有 COST_REALIZED 流水」的单号集合（按 biz_no = 重估单号判，不是 biz_id） */
    private Set<String> realizedFlowDocNos(List<InvCostAdjust> docs) {
        if (docs.isEmpty()) {
            return Set.of();
        }
        List<String> docNos = new ArrayList<>(docs.size());
        for (InvCostAdjust d : docs) {
            docNos.add(d.getDocNo());
        }
        Set<String> set = new HashSet<>();
        for (InvTransaction t : transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getTransType, COST_REALIZED)
                .in(InvTransaction::getBizNo, docNos))) {
            set.add(t.getBizNo());
        }
        return set;
    }

    private RevaluationReconcileView.GapRow newRow(InvCostAdjust d, BigDecimal diff, BigDecimal real,
                                                   BigDecimal net) {
        RevaluationReconcileView.GapRow row = new RevaluationReconcileView.GapRow();
        row.setDocNo(d.getDocNo());
        row.setWorkOrderNo(d.getWorkOrderNo());
        row.setBizDate(d.getCreatedTime() == null ? null : d.getCreatedTime().toLocalDate());
        row.setInStockAmount(diff);
        row.setRealizedAmount(real);
        row.setExpectedAmount(diff.add(real));
        row.setVoucherNetCr(net);
        return row;
    }

    private void addToBucket(RevaluationReconcileView.GapBucket bucket, String docNo, BigDecimal amount) {
        bucket.setDocCount(bucket.getDocCount() + 1);
        bucket.setAmount(bucket.getAmount().add(nz(amount)));
        if (bucket.getDocNos().size() < MAX_DOC_NOS) {
            bucket.getDocNos().add(docNo);
        } else {
            bucket.setTruncated(true);
        }
    }

    private void fillBucketLabels(RevaluationReconcileView.GapBucket bucket, String code, String label) {
        bucket.setCode(code);
        bucket.setLabel(label);
    }

    private RevaluationRepairResult.Item item(String docNo, String action, String result, BigDecimal amount,
                                              String voucherDocNo, String reason) {
        RevaluationRepairResult.Item it = new RevaluationRepairResult.Item();
        it.setDocNo(docNo);
        it.setAction(action);
        it.setResult(result);
        it.setAmount(nz(amount));
        it.setVoucherDocNo(voucherDocNo);
        it.setReason(reason);
        return it;
    }

    private static YearMonth parsePeriod(String period) {
        if (period == null || period.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "会计期间不能为空（形如 2026-12）");
        }
        try {
            return YearMonth.parse(period.trim());
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "会计期间格式应为 yyyy-MM：" + period);
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String money(BigDecimal v) {
        return nz(v).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * 重估单 → 它所属的完工入库流水 id。
     *
     * <p>{@code InvCostAdjust.transId} 指向的是重估单自己那笔 {@code COST_ADJ} 流水，
     * 而 {@code COST_REALIZED} 的历史 33 笔把 {@code biz_id} 指到了**入库流水**上
     * （闸门 SQL {@code biz_id IN (SELECT id FROM inv_transaction WHERE trans_type='MES_IN')}
     * 就靠这一列圈定「只算挂在完工入库上的重估」）。所以这里要多跳一层：
     * 重估流水 → 它的 biz_id（入库流水）。跳不到就退化为原值，绝不写 null。
     */
    private Long resolveReceiptFlowId(InvCostAdjust d) {
        Long transId = d.getTransId();
        if (transId == null) {
            return d.getId();
        }
        InvTransaction adjFlow = transactionMapper.selectById(transId);
        if (adjFlow == null || adjFlow.getBizId() == null) {
            return transId;
        }
        InvTransaction receipt = transactionMapper.selectById(adjFlow.getBizId());
        if (receipt != null && "MES_IN".equals(receipt.getTransType())) {
            return receipt.getId();
        }
        return transId;
    }
}
