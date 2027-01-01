package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.report.dto.StockGapRebookRequest;
import com.yichen.report.dto.StockGapRebookResult;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.dto.VoucherGapRow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 存货缺口单据重记账（M131，设计见 {@code docs/stock-gap-rebook-design.md}）。
 *
 * <p>处置对象是 M57 缺口台账里那两类「凭证载体缺了」的单：
 * <ul>
 *   <li>{@code VOIDED}：单据与库存都在、凭证被作废了 → <b>照抄原 VOID 凭证的分录</b>重出一张。
 *       照抄而不是按族重算，是因为原凭证本来就是对的（真机 7 张 73.50 = 7 × 10.5 一分不差），
 *       重算等于让两套口径去打同一笔账（坑 224）。</li>
 *   <li>{@code MISSING}：库存动过、凭证一条都没有 → 按族模板重出，未登记模板的族拒绝修
 *       （不猜科目，猜错了是第二笔错账）。</li>
 * </ul>
 *
 * <p><b>不动的三样东西</b>：原 VOID 凭证（保留作废这个审计事实）、库存流水、单据状态。
 * 不「复活」原凭证、不回滚库存——真机上这 10 张的货确实在库，错的是总账少了这一笔。</p>
 *
 * <p>幂等键是 {@code biz_no + "-REBOOK"}，新凭证<b>用原单据的 {@code biz_id}</b>。
 * 难点在 {@code uk_fin_voucher_biz} 是 {@code (tenant_id, biz_type, biz_id)} 且<b>不过滤 status</b>：
 * 原 VOID 凭证仍占着坑，直接用原 id 重出会被唯一索引挡掉（这就是真机那 7 张长期「只能看不能修」的原因）。</p>
 *
 * <p>解决办法是<b>腾坑</b>而不是换 id 绕开：先把原 VOID 凭证的 {@code biz_id} 挪到负数段、
 * {@code biz_no} 加 {@code -VOID} 后缀（墓碑），唯一索引的坑就空出来了，新凭证用原 {@code biz_id} 落到
 * 该单据名下——<b>台账按 {@code (族, biz_id)} 对账，只有这样重记账后的凭证才会被算进原单据</b>。
 * 第一版用「新凭证取负 id」绕开，台账立刻多出「作废 −120 + 无库存流水 +120」一对假缺口
 * （合计虽为 0，单据级看着仍不平），这是必须腾坑的实证。墓碑凭证由凭证侧聚合跳过（{@code biz_id < 0}）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockGapRebookService {

    /** 新凭证的单号后缀，同时充当幂等键 */
    public static final String REBOOK_SUFFIX = "-REBOOK";

    /** 被腾坑的原作废凭证的单号后缀（它的 biz_id 被挪到负数段，标记「已作废、不参与对账」） */
    public static final String VOID_SUFFIX = "-VOID";

    public static final String RESULT_CREATED = "CREATED";
    public static final String RESULT_SKIPPED = "SKIPPED";
    public static final String RESULT_SKIPPED_ZERO = "SKIPPED_ZERO";
    public static final String RESULT_FAILED = "FAILED";

    /**
     * {@code MISSING} 类的族模板：{@code [借方科目, 贷方科目]}。
     *
     * <p>只登记「科目摆法唯一确定」的族。没有登记就拒绝修——真机只有采购入库与销售出库两种，
     * 多登记一个错模板就多一类错账。新增族时照 {@code PurchaseReceiveService.markApproved}
     * 里的实际分录登记，不要凭直觉写。</p>
     */
    private static final Map<String, String[]> MISSING_TEMPLATES = Map.of(
            "PURCHASE_RECEIVE", new String[]{"1405", "2202"},
            "SALES_DELIVERY", new String[]{"6401", "1405"},
            "PROD_RECEIPT", new String[]{"1405", "5001"});

    private static final int SCAN_LIMIT = 1000;

    /** 判「金额为 0」的容差：按界面显示精度取 1 分（AGENTS.md 坑 42），与缺口台账的 isZero 同口径 */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final VoucherGapService voucherGapService;
    private final InvTransactionMapper transactionMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinanceService financeService;

    public StockGapRebookResult rebook(StockGapRebookRequest request) {
        LocalDate asOf = request.getAsOf() != null ? request.getAsOf() : LocalDate.now().minusDays(1);
        Set<String> want = new LinkedHashSet<>();
        if (request.getDocNos() != null) {
            for (String docNo : request.getDocNos()) {
                if (StringUtils.hasText(docNo)) {
                    want.add(docNo.trim());
                }
            }
        }
        StockGapRebookResult result = new StockGapRebookResult();
        result.setAsOf(asOf);

        VoucherGapResponse gap = voucherGapService.reconcile(asOf, null, SCAN_LIMIT);
        List<VoucherGapRow> rows = gap.getRows() == null ? List.of() : gap.getRows();

        // 点名但不在「可修」两类里的单号：如实说明修不了，不要静默跳过
        Map<String, VoucherGapRow> known = new LinkedHashMap<>();
        for (VoucherGapRow row : rows) {
            if (StringUtils.hasText(row.getBizNo())) {
                known.putIfAbsent(row.getBizNo(), row);
            }
        }
        if (!want.isEmpty()) {
            for (String docNo : want) {
                VoucherGapRow row = known.get(docNo);
                if (row == null) {
                    result.getItems().add(item(docNo, null, RESULT_SKIPPED, BigDecimal.ZERO, null,
                            "截止日台账里没有这张单（可能已平或不在扫描范围）"));
                } else if (!isRepairable(row)) {
                    result.getItems().add(item(docNo, row.getStatus(), RESULT_SKIPPED,
                            nz(row.getInvAmount()), null, whyNotRepairable(row)));
                }
            }
        }

        for (VoucherGapRow row : rows) {
            if (!isRepairable(row)) {
                continue;
            }
            String docNo = row.getBizNo();
            if (!want.isEmpty() && !want.contains(docNo)) {
                continue;
            }
            result.getItems().add(rebookOne(row));
        }

        tally(result);
        return result;
    }

    /** 该业务族有没有登记重记账模板（没有就不许点「重记账」，免得点成失败） */
    public static boolean hasTemplate(String bizType) {
        return bizType != null && MISSING_TEMPLATES.containsKey(bizType);
    }

    /** 两类「凭证载体缺了」才算可修；无单号汇总行也修不了（摊不回具体单据） */
    public static boolean isRepairable(VoucherGapRow row) {
        boolean statusOk = VoucherGapService.MISSING.equals(row.getStatus())
                || VoucherGapService.VOIDED.equals(row.getStatus());
        if (!statusOk || !StringUtils.hasText(row.getBizNo())
                || nz(row.getInvAmount()).abs().compareTo(TOLERANCE) < 0) {
            return false;
        }
        // VOIDED 照抄不挑族；MISSING 必须族模板已登记，否则点下去只能失败
        return VoucherGapService.VOIDED.equals(row.getStatus()) || hasTemplate(row.getBizType());
    }

    private String whyNotRepairable(VoucherGapRow row) {
        String status = row.getStatus();
        if (VoucherGapService.MISSING.equals(status) || VoucherGapService.VOIDED.equals(status)) {
            if (!StringUtils.hasText(row.getBizNo())) {
                return "没有业务单号，摊不回具体单据，只能人去核";
            }
            if (nz(row.getInvAmount()).abs().compareTo(TOLERANCE) < 0) {
                return "库存流水金额为 0，不需要凭证";
            }
            if (VoucherGapService.MISSING.equals(status) && !hasTemplate(row.getBizType())) {
                return "业务类型 " + row.getBizType() + " 还没登记重记账模板（不猜科目），请人核";
            }
        }
        return "状态是 " + row.getStatusName() + "，重记账修不了（金额差/孤儿凭证要人去核）";
    }

    private StockGapRebookResult.Item rebookOne(VoucherGapRow row) {
        String docNo = row.getBizNo();
        BigDecimal invAmount = nz(row.getInvAmount()).abs().setScale(4, RoundingMode.HALF_UP);
        String rebookBizNo = docNo + REBOOK_SUFFIX;

        // 幂等：已有 REBOOK 凭证就跳过（不看 status——作废过也算重记过了，要人去核）
        FinVoucher existed = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizNo, rebookBizNo)
                .last("LIMIT 1"));
        if (existed != null) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED, nz(row.getInvAmount()),
                    existed.getDocNo(), "已重记账过（" + existed.getDocNo() + "），原凭证 "
                            + (isVoid(existed) ? "已作废，请人核" : "有效"));
        }
        if (invAmount.compareTo(TOLERANCE) < 0) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED_ZERO, BigDecimal.ZERO, null,
                    "库存流水金额为 0，不需要凭证（坑 45：0 金额不能塞给 post）");
        }

        boolean voided = VoucherGapService.VOIDED.equals(row.getStatus());
        VoucherPostRequest req;
        FinVoucher tombstoned = null;
        try {
            req = voided ? buildFromVoidVoucher(row, rebookBizNo) : buildFromTemplate(row, rebookBizNo, invAmount);
            if (voided) {
                // 腾坑必须在 post 之前：唯一索引挡的是「同一 (族, biz_id) 已有凭证」
                tombstoned = tombstone(originalOf(row));
            }
        } catch (BusinessException e) {
            return item(docNo, row.getStatus(), RESULT_FAILED, nz(row.getInvAmount()), null, e.getMessage());
        }
        try {
            FinVoucher created = financeService.post(req);
            return item(docNo, row.getStatus(), RESULT_CREATED, nz(row.getInvAmount()),
                    created.getDocNo(), req.getRemark());
        } catch (RuntimeException e) {
            // 墓碑要挪回来，否则下一次重记账找不到原作废凭证，这张单就永久修不了了
            if (tombstoned != null) {
                restoreTombstone(tombstoned);
            }
            log.warn("M131 重记账失败 {}：{}", docNo, e.getMessage());
            return item(docNo, row.getStatus(), RESULT_FAILED, nz(row.getInvAmount()), null, e.getMessage());
        }
    }

    /** 原 VOID 凭证挪成墓碑：biz_id 转负、biz_no 加后缀，腾出唯一索引的坑 */
    private FinVoucher tombstone(FinVoucher original) {
        FinVoucher patch = new FinVoucher();
        patch.setId(original.getId());
        patch.setBizId(-Math.abs(original.getBizId()));
        patch.setBizNo(original.getBizNo() + VOID_SUFFIX);
        patch.setRemark((StringUtils.hasText(original.getRemark()) ? original.getRemark() + "；" : "")
                + "已作废，biz_id 转负不再参与单据级对账（M131）");
        voucherMapper.updateById(patch);
        return original;
    }

    /** post 失败时把墓碑挪回原状（补偿，非事务） */
    private void restoreTombstone(FinVoucher original) {
        FinVoucher patch = new FinVoucher();
        patch.setId(original.getId());
        patch.setBizId(Math.abs(original.getBizId()));
        String bizNo = original.getBizNo();
        patch.setBizNo(bizNo.endsWith(VOID_SUFFIX) ? bizNo.substring(0, bizNo.length() - VOID_SUFFIX.length()) : bizNo);
        voucherMapper.updateById(patch);
    }

    private FinVoucher originalOf(VoucherGapRow row) {
        FinVoucher original = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, row.getBizType())
                .eq(FinVoucher::getBizId, row.getBizId())
                .eq(FinVoucher::getStatus, "VOID")
                .orderByDesc(FinVoucher::getId)
                .last("LIMIT 1"));
        if (original == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "原作废凭证已找不到，无法照抄，请人核");
        }
        return original;
    }

    /** VOIDED：照抄原 VOID 凭证的分录（科目 / 借贷 / 摘要逐行搬），不重算金额 */
    private VoucherPostRequest buildFromVoidVoucher(VoucherGapRow row, String rebookBizNo) {
        FinVoucher original = originalOf(row);
        List<FinVoucherLine> originalLines = lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, original.getId())
                .orderByAsc(FinVoucherLine::getLineNo));
        if (originalLines.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "原作废凭证 " + original.getDocNo() + " 没有分录，无法照抄");
        }
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        for (FinVoucherLine line : originalLines) {
            VoucherPostRequest.Line copy = new VoucherPostRequest.Line();
            copy.setSubjectCode(line.getSubjectCode());
            copy.setSummary(StringUtils.hasText(line.getSummary()) ? line.getSummary() : "重记账-" + row.getBizNo());
            copy.setDebitAmount(nz(line.getDebitAmount()));
            copy.setCreditAmount(nz(line.getCreditAmount()));
            lines.add(copy);
        }
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(row.getBizType());
        // 用原单据 biz_id：原 VOID 凭证已腾到负数段，坑位空出来了，
        // 落回原单据名下账才能被台账算进这张单（见类注释「腾坑」）
        req.setBizId(row.getBizId());
        req.setBizNo(rebookBizNo);
        req.setVoucherDate(original.getVoucherDate());
        req.setLines(lines);
        req.setRemark("重记账：原凭证 " + original.getDocNo() + " 已作废，库存与单据仍在（M131）");
        return req;
    }

    /** MISSING：按族模板重出（金额取流水绝对值，方向由模板决定，坑 44） */
    private VoucherPostRequest buildFromTemplate(VoucherGapRow row, String rebookBizNo, BigDecimal amount) {
        String[] template = MISSING_TEMPLATES.get(row.getBizType());
        if (template == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "业务类型 " + row.getBizType() + " 还没登记重记账模板（不猜科目），请人核");
        }
        List<InvTransaction> flows = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizType, row.getBizType())
                .eq(InvTransaction::getBizId, row.getBizId())
                .orderByAsc(InvTransaction::getId));
        if (flows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "找不到该单的库存流水，无法确定记账日期");
        }
        InvTransaction first = flows.get(0);

        VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
        debit.setSubjectCode(template[0]);
        debit.setSummary("重记账-" + row.getBizNo());
        debit.setDebitAmount(amount);
        VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
        credit.setSubjectCode(template[1]);
        credit.setSummary("重记账-" + row.getBizNo());
        credit.setCreditAmount(amount);

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(row.getBizType());
        // 缺凭证的单据本来就没有凭证占坑，直接落回原单据 biz_id
        req.setBizId(row.getBizId());
        req.setBizNo(rebookBizNo);
        // 业务发生日，不是今天：补历史期间的账不能落到当期（坑 77 同源）
        req.setVoucherDate(first.getTransTime() == null
                ? LocalDate.now() : first.getTransTime().toLocalDate());
        req.setLines(List.of(debit, credit));
        req.setRemark("重记账：该单库存已动但凭证缺失（M131）");
        return req;
    }

    private void tally(StockGapRebookResult result) {
        long repaired = 0;
        long skipped = 0;
        long zero = 0;
        long failed = 0;
        BigDecimal amount = BigDecimal.ZERO;
        for (StockGapRebookResult.Item item : result.getItems()) {
            if (RESULT_CREATED.equals(item.getResult())) {
                repaired++;
                amount = amount.add(nz(item.getAmount()));
            } else if (RESULT_SKIPPED.equals(item.getResult())) {
                skipped++;
            } else if (RESULT_SKIPPED_ZERO.equals(item.getResult())) {
                zero++;
            } else if (RESULT_FAILED.equals(item.getResult())) {
                failed++;
            }
        }
        result.setRepaired(repaired);
        result.setSkipped(skipped);
        result.setSkippedZeroAmount(zero);
        result.setFailed(failed);
        result.setRequested(repaired + skipped + zero + failed);
        result.setRepairedAmount(amount);
        result.setMessage("重记账 " + repaired + " 张（合计 "
                + amount.setScale(2, RoundingMode.HALF_UP).toPlainString() + "），跳过 " + skipped
                + " 张已存在、" + zero + " 张 0 金额，" + failed + " 张失败");
    }

    private static StockGapRebookResult.Item item(String docNo, String action, String result,
                                                  BigDecimal amount, String voucherDocNo, String reason) {
        StockGapRebookResult.Item item = new StockGapRebookResult.Item();
        item.setDocNo(docNo);
        item.setAction(action);
        item.setResult(result);
        item.setAmount(nz(amount));
        item.setVoucherDocNo(voucherDocNo);
        item.setReason(reason);
        return item;
    }

    private static boolean isVoid(FinVoucher voucher) {
        return "VOID".equals(voucher.getStatus());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
