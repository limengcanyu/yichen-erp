package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BillPayableActionRequest;
import com.yichen.finance.dto.BillPayableSaveRequest;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinBillPayable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinBillPayableMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 应付票据（M80）：开票登记（借 2202 / 贷 2201 + 核销应付）→ 到期付款（借 2201 / 贷 1002）
 * 或退票（借 2201 / 贷 2202 + 新开应付）。
 *
 * <p>口径见 docs/bill-payable-design.md：
 * <ul>
 *   <li>开票必须关联一张未结应付（D2）；票面 ≤ 未结（D3），部分核销可以、票据不拆</li>
 *   <li>两个动作都是终态，不做任何反做（D7）；不提供删除（D6）</li>
 *   <li><b>到期付款不经 {@code fin_settlement}</b>（D13）：付款的对方科目就是 2201 本身，
 *       没有 2202 可核销；走核销会让应付详情里多出一笔与应付金额无关的记录</li>
 *   <li>退票新开的应付<b>不回滚</b>原应付（§5-⑤）：原应付已核销，回滚会让已核销记录消失</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class BillPayableService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static final String SUBJECT_BANK = "1002";
    private static final String SUBJECT_AP = "2202";
    private static final String SUBJECT_BILL_PAYABLE = "2201";

    /** 退票新开应付的业务类型：一眼能看出「这笔应付是票据退回来的」 */
    public static final String BIZ_TYPE_DISHONOR = "BILL_PAYABLE_DISHONOR";
    /** 退票查不到原应付时的账期兜底天数（坑 65：查不到就兜底 + 留痕） */
    private static final int FALLBACK_TERM_DAYS = 30;

    private final FinBillPayableMapper billMapper;
    private final FinPayableMapper payableMapper;
    private final ArapService arapService;
    private final FinanceService financeService;

    // ------------------------------------------------------------------ 查询

    public IPage<FinBillPayable> page(long pageNum, long pageSize, String status, String keyword,
                                      Long supplierId, LocalDate dueFrom, LocalDate dueTo, Boolean onlyOverdue) {
        LambdaQueryWrapper<FinBillPayable> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status)) wrapper.eq(FinBillPayable::getStatus, status);
        if (supplierId != null) wrapper.eq(FinBillPayable::getSupplierId, supplierId);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinBillPayable::getDocNo, keyword)
                    .or().like(FinBillPayable::getBillNo, keyword)
                    .or().like(FinBillPayable::getSupplierName, keyword));
        }
        if (dueFrom != null) wrapper.ge(FinBillPayable::getDueDate, dueFrom);
        if (dueTo != null) wrapper.le(FinBillPayable::getDueDate, dueTo);
        if (Boolean.TRUE.equals(onlyOverdue)) {
            wrapper.eq(FinBillPayable::getStatus, FinBillPayable.STATUS_ISSUED)
                    .lt(FinBillPayable::getDueDate, LocalDate.now());
        }
        wrapper.orderByDesc(FinBillPayable::getCreatedTime);
        return billMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public FinBillPayable detail(Long id) {
        FinBillPayable bill = billMapper.selectById(id);
        if (bill == null) throw new BusinessException(ErrorCode.NOT_FOUND, "票据不存在");
        return bill;
    }

    /**
     * 可核销应付下拉：同供应商、未结清、未结 > 0。
     * <p>与 {@code BillReceivableService.payableOptions} 逻辑相同（两个 service 各 6 行、不互相依赖），
     * 口径必须一致：「`OPEN/PARTIAL` + LIMIT 100」。
     */
    public List<FinPayable> payableOptions(Long supplierId) {
        LambdaQueryWrapper<FinPayable> wrapper = new LambdaQueryWrapper<>();
        if (supplierId != null) wrapper.eq(FinPayable::getSupplierId, supplierId);
        wrapper.in(FinPayable::getStatus, "OPEN", "PARTIAL")
                .orderByDesc(FinPayable::getBizDate)
                .last("LIMIT 100");
        return payableMapper.selectList(wrapper);
    }

    // ------------------------------------------------------------------ 开票

    /**
     * 开票登记：插票据 → 借 2202 / 贷 2201 并核销应付 → 回填 settlement 与凭证。
     * <p>三件事同一事务：核销成功但票据没落库、或票据落了库但凭证失败，都是「账实不符」。
     */
    @Transactional
    public FinBillPayable create(BillPayableSaveRequest req) {
        validateBasics(req);
        FinPayable ap = requirePayable(req.getPayableId());
        if (!ap.getSupplierId().equals(req.getSupplierId())) {
            // doSettle 只校验「金额 ≤ 未结」，从不校验归属——这里不拦就能「选 X 核销 Y 的应付」
            throw new BusinessException(ErrorCode.PARAM_ERROR, "选中的应付单不属于该供应商");
        }
        if (!"OPEN".equals(ap.getStatus()) && !"PARTIAL".equals(ap.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "应付单 " + ap.getDocNo() + " 已结清或状态不允许开票");
        }
        BigDecimal unsettled = unsettled(ap);
        if (unsettled.compareTo(req.getAmount()) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "票面金额超过应付未结金额（剩余 " + unsettled.toPlainString()
                            + "），票据不能拆，请先调整应付或换一张票");
        }
        if (existsBillNo(req.getBillNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票号 " + req.getBillNo().trim() + " 已登记过");
        }

        FinBillPayable bill = new FinBillPayable();
        bill.setSupplierId(req.getSupplierId());
        bill.setSupplierName(trimTo(req.getSupplierName(), 100));
        bill.setBillType(req.getBillType().trim().toUpperCase());
        bill.setBillNo(req.getBillNo().trim());
        // 收款人：为空时取供应商名（§5-② V5）
        String payee = trimTo(req.getPayee(), 100);
        bill.setPayee(payee != null ? payee : trimTo(req.getSupplierName(), 100));
        bill.setAcceptor(trimTo(req.getAcceptor(), 100));
        bill.setIssueDate(req.getIssueDate());
        bill.setDueDate(req.getDueDate());
        bill.setAmount(req.getAmount().setScale(4, RoundingMode.HALF_UP));
        bill.setStatus(FinBillPayable.STATUS_ISSUED);
        bill.setSourcePayableId(ap.getId());
        bill.setSourcePayableNo(ap.getDocNo());
        bill.setRemark(trimTo(req.getRemark(), 500));
        bill.setDocNo(generateDocNo());
        billMapper.insert(bill);

        // 借 2202 / 贷 2201 并核销应付：走 ArapService 的票据通道，不自己拼凭证（§5-①）
        SettleRequest settle = new SettleRequest();
        settle.setAmount(bill.getAmount());
        settle.setSettleDate(bill.getIssueDate());
        settle.setMethod(ArapService.METHOD_BILL_PAYABLE);
        ArapService.BillSettleResult result = arapService.settleWithBill("PAY", ap.getId(), settle,
                bill.getDocNo());

        bill.setSettlementId(result.settlement().getId());
        bill.setSettleVoucherId(result.voucher() == null ? null : result.voucher().getId());
        bill.setSettleVoucherNo(result.voucher() == null ? null : result.voucher().getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 到期付款

    /** 到期付款：借 2201 / 贷 1002，终态 PAID（不经 fin_settlement，D13） */
    @Transactional
    public FinBillPayable pay(Long id, BillPayableActionRequest req) {
        FinBillPayable bill = requireActionable(id, "付款");
        LocalDate payDate = actionDate(bill, req, "付款");
        BigDecimal amount = bill.getAmount();

        String summary = "票据付款 " + bill.getDocNo();
        VoucherPostRequest post = voucher(bill, payDate, VoucherBizType.BILL_PAY, summary);
        // 行序：先借后贷（坑 140）
        post.setLines(List.of(
                line(summary, SUBJECT_BILL_PAYABLE, amount, null),
                line(summary, SUBJECT_BANK, null, amount)));
        FinVoucher voucher = financeService.post(post);

        bill.setStatus(FinBillPayable.STATUS_PAID);
        bill.setPayDate(payDate);
        bill.setPayVoucherId(voucher == null ? null : voucher.getId());
        bill.setPayVoucherNo(voucher == null ? null : voucher.getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 退票

    /**
     * 退票：借 2201 / 贷 2202，并新开一张 {@code BILL_PAYABLE_DISHONOR} 应付。
     * <p><b>不回滚原应付</b>——它已经核销掉了（SETTLED），回滚会让已核销记录消失。
     * 退票是「欠款重新产生」，不是「撤销核销」（§5-⑤）。
     */
    @Transactional
    public FinBillPayable dishonor(Long id, BillPayableActionRequest req) {
        FinBillPayable bill = requireActionable(id, "退票");
        LocalDate dishonorDate = actionDate(bill, req, "退票");
        String reason = req == null ? null : trimTo(req.getReason(), 200);
        if (!StringUtils.hasText(reason)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退票原因必填（谁告知、凭什么）");
        }
        BigDecimal amount = bill.getAmount();

        String summary = "票据退票 " + bill.getDocNo();
        VoucherPostRequest post = voucher(bill, dishonorDate, VoucherBizType.BILL_PAYABLE_DISHONOR, summary);
        post.setLines(List.of(
                line(summary, SUBJECT_BILL_PAYABLE, amount, null),
                line(summary, SUBJECT_AP, null, amount)));
        FinVoucher voucher = financeService.post(post);

        // 新开应付：due_date 沿原应付（D11），原应付查不到就退票日 + 30 天兜底
        LocalDate dueDate = dishonorDate.plusDays(FALLBACK_TERM_DAYS);
        List<FinPayable> sources = arapService.payablesByIds(List.of(bill.getSourcePayableId()));
        if (!sources.isEmpty() && sources.get(0).getDueDate() != null) {
            dueDate = sources.get(0).getDueDate();
        }
        ArapCreateRequest create = new ArapCreateRequest();
        create.setPartnerId(bill.getSupplierId());
        create.setBizType(BIZ_TYPE_DISHONOR);
        create.setBizId(bill.getId());
        create.setBizNo(bill.getDocNo());
        create.setAmount(amount);
        create.setDueDate(dueDate);
        create.setBizDate(dishonorDate);
        create.setRemark("票据退票自 " + bill.getDocNo() + "：" + reason);
        FinPayable reopened = arapService.ensurePayable(create);

        bill.setStatus(FinBillPayable.STATUS_DISHONORED);
        bill.setDishonorDate(dishonorDate);
        bill.setDishonorReason(reason);
        bill.setDishonorVoucherId(voucher == null ? null : voucher.getId());
        bill.setDishonorVoucherNo(voucher == null ? null : voucher.getDocNo());
        bill.setDishonorPayableId(reopened.getId());
        bill.setDishonorPayableNo(reopened.getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 内部

    private void validateBasics(BillPayableSaveRequest req) {
        if (req == null || req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择供应商");
        }
        if (req.getPayableId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要核销的应付单（不做无来源开票）");
        }
        if (!StringUtils.hasText(req.getBillNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票号必填");
        }
        if (req.getBillNo().trim().length() > 64) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票号不能超过 64 个字符");
        }
        String type = req.getBillType() == null ? "" : req.getBillType().trim().toUpperCase();
        if (!FinBillPayable.TYPE_BANK_ACCEPT.equals(type)
                && !FinBillPayable.TYPE_COMMERCIAL_ACCEPT.equals(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票据类型只能是银行承兑或商业承兑");
        }
        if (!StringUtils.hasText(req.getAcceptor())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "承兑人必填（银承填银行名，商承填我方公司名）");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票面金额必须大于 0");
        }
        if (req.getIssueDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开票日必填");
        }
        if (req.getDueDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "到期日必填");
        }
        if (req.getIssueDate().isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开票日不能晚于今天");
        }
        if (!req.getDueDate().isAfter(req.getIssueDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "到期日必须晚于开票日");
        }
    }

    private boolean existsBillNo(String billNo) {
        Long count = billMapper.selectCount(new LambdaQueryWrapper<FinBillPayable>()
                .eq(FinBillPayable::getBillNo, billNo.trim()));
        return count != null && count > 0;
    }

    private FinPayable requirePayable(Long id) {
        FinPayable ap = payableMapper.selectById(id);
        if (ap == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
        }
        return ap;
    }

    /** 三态守卫：只有 ISSUED 可动作，文案按状态分开（坑 18） */
    private FinBillPayable requireActionable(Long id, String action) {
        FinBillPayable bill = billMapper.selectById(id);
        if (bill == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "票据不存在");
        }
        if (!bill.isActionable()) {
            String label = switch (bill.getStatus()) {
                case FinBillPayable.STATUS_PAID -> "已付款";
                case FinBillPayable.STATUS_DISHONORED -> "已退票";
                default -> bill.getStatus();
            };
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "票据 " + bill.getDocNo() + " " + label + "，不能再次" + action);
        }
        return bill;
    }

    private LocalDate actionDate(FinBillPayable bill, BillPayableActionRequest req, String action) {
        LocalDate date = req == null || req.getActionDate() == null ? LocalDate.now() : req.getActionDate();
        if (date.isBefore(bill.getIssueDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, action + "日不能早于开票日");
        }
        if (date.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, action + "日不能晚于今天");
        }
        return date;
    }

    private VoucherPostRequest voucher(FinBillPayable bill, LocalDate date, VoucherBizType type,
                                       String summary) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(type.name());
        req.setBizId(bill.getId());
        req.setBizNo(bill.getDocNo());
        req.setVoucherDate(date);
        req.setRemark(summary + "，票号 " + bill.getBillNo()
                + (StringUtils.hasText(bill.getSupplierName()) ? "，供应商 " + bill.getSupplierName() : ""));
        return req;
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit,
                                         BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    private BigDecimal unsettled(FinPayable ap) {
        return nvl(ap.getAmount()).subtract(nvl(ap.getSettledAmount()));
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private void requireUpdated(int rows, String label) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, label + "已被他人修改，请刷新后重试");
        }
    }

    private String trimTo(String value, int max) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /** 单号：BP + yyyyMMdd + 3 位流水，查最大号含已删除（坑 17） */
    private String generateDocNo() {
        String prefix = "BP" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String maxDocNo = billMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 单号被人工改过就从头开始，唯一索引会兜住冲突
            }
        }
        return prefix + String.format("%03d", seq);
    }
}
