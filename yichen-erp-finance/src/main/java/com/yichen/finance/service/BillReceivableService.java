package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BillActionRequest;
import com.yichen.finance.dto.BillReceivableSaveRequest;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinBillReceivable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinBillReceivableMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 应收票据（M79）：收票登记（记账 + 核销应收）→ 托收 / 贴现 / 背书 / 拒付。
 *
 * <p>口径见 docs/bill-receivable-design.md，六条最容易改坏的：
 * <ol>
 *   <li><b>收票复用 {@link ArapService} 的核销通道</b>（{@code settleWithBill}），只把结算科目换成 1121——
 *       超额校验、状态推进、乐观锁、{@code fin_settlement} 留痕、期间关账回滚全都白拿，
 *       绝不在这里自己拼一份「借 1121 / 贷 1122」（§5-①）。</li>
 *   <li><b>必须关联一张未结应收</b>（D2）：否则总账降了 1122、账龄表没有行。</li>
 *   <li><b>票面 ≤ 未结余额</b>：小于 = 部分核销（可以），大于 = 拒（D3/D5，票据不拆）。</li>
 *   <li><b>四个动作都是从 RECEIVED 出发的终态</b>，没有任何反做（D7）。</li>
 *   <li><b>贴现息 = 票面 × rate/100 × days / 360</b>，三个数都落库便于事后复核；息为 0 不出 6604 行（坑 35）。</li>
 *   <li><b>拒付不开反向凭证撤销原核销</b>，而是新开一张 {@code BILL_DISHONOR} 应收：撤销会让已核销记录
 *       消失，账龄无法解释「这笔钱什么时候又欠回来的」。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class BillReceivableService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static final String SUBJECT_BILL = "1121";
    private static final String SUBJECT_AR = "1122";
    private static final String SUBJECT_BANK = "1002";
    /** 财务费用：贴现息进这里 */
    private static final String SUBJECT_FINANCE_EXP = "6604";

    /** 贴现天数基准：银行承兑贴现一律按 360 天年基准（不是 365） */
    private static final BigDecimal DAYS_BASE = new BigDecimal("360");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    /** 拒付新开应收的业务类型：一眼能看出「这笔应收是票据退回来的」 */
    public static final String BIZ_TYPE_DISHONOR = "BILL_DISHONOR";

    private final FinBillReceivableMapper billMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final ArapService arapService;
    private final FinanceService financeService;

    // ------------------------------------------------------------------ 查询

    public IPage<FinBillReceivable> page(long pageNum, long pageSize, String status, String keyword,
                                         Long customerId, LocalDate dueFrom, LocalDate dueTo, Boolean onlyOverdue) {
        LambdaQueryWrapper<FinBillReceivable> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status)) wrapper.eq(FinBillReceivable::getStatus, status);
        if (customerId != null) wrapper.eq(FinBillReceivable::getCustomerId, customerId);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinBillReceivable::getDocNo, keyword)
                    .or().like(FinBillReceivable::getBillNo, keyword)
                    .or().like(FinBillReceivable::getCustomerName, keyword));
        }
        if (dueFrom != null) wrapper.ge(FinBillReceivable::getDueDate, dueFrom);
        if (dueTo != null) wrapper.le(FinBillReceivable::getDueDate, dueTo);
        if (Boolean.TRUE.equals(onlyOverdue)) {
            wrapper.eq(FinBillReceivable::getStatus, FinBillReceivable.STATUS_RECEIVED)
                    .lt(FinBillReceivable::getDueDate, LocalDate.now());
        }
        wrapper.orderByDesc(FinBillReceivable::getCreatedTime);
        return billMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public FinBillReceivable detail(Long id) {
        FinBillReceivable bill = billMapper.selectById(id);
        if (bill == null) throw new BusinessException(ErrorCode.NOT_FOUND, "票据不存在");
        return bill;
    }

    /** 可核销应收下拉：同客户、未结清、未结 > 0（前端还要按票面再筛一次，但后端不采信） */
    public List<FinReceivable> receivableOptions(Long customerId) {
        LambdaQueryWrapper<FinReceivable> wrapper = new LambdaQueryWrapper<>();
        if (customerId != null) wrapper.eq(FinReceivable::getCustomerId, customerId);
        wrapper.in(FinReceivable::getStatus, "OPEN", "PARTIAL")
                .orderByDesc(FinReceivable::getBizDate)
                .last("LIMIT 100");
        return receivableMapper.selectList(wrapper);
    }

    /** 可背书应付下拉：同供应商、未结 > 0 */
    public List<FinPayable> payableOptions(Long supplierId) {
        LambdaQueryWrapper<FinPayable> wrapper = new LambdaQueryWrapper<>();
        if (supplierId != null) wrapper.eq(FinPayable::getSupplierId, supplierId);
        wrapper.in(FinPayable::getStatus, "OPEN", "PARTIAL")
                .orderByDesc(FinPayable::getBizDate)
                .last("LIMIT 100");
        return payableMapper.selectList(wrapper);
    }

    // ------------------------------------------------------------------ 收票

    /**
     * 收票登记：插票据 → 借 1121 / 贷 1122 并核销应收 → 回填 settlement 与凭证。
     * <p>三件事同一事务：核销成功但票据没落库、或票据落了库但凭证失败，都是「账实不符」。
     */
    @Transactional
    public FinBillReceivable create(BillReceivableSaveRequest req) {
        validateBasics(req);
        FinReceivable ar = requireReceivable(req.getReceivableId());
        if (!ar.getCustomerId().equals(req.getCustomerId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "选中的应收单不属于该客户");
        }
        if (unsettled(ar).compareTo(req.getAmount()) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "票面金额超过应收未结金额（剩余 " + unsettled(ar).toPlainString()
                            + "），票据不能拆，请先调整应收或换一张票");
        }

        FinBillReceivable bill = new FinBillReceivable();
        bill.setCustomerId(req.getCustomerId());
        bill.setCustomerName(trimTo(req.getCustomerName(), 100));
        bill.setBillType(req.getBillType().trim().toUpperCase());
        bill.setBillNo(req.getBillNo().trim());
        bill.setDrawer(trimTo(req.getDrawer(), 100));
        bill.setAcceptor(trimTo(req.getAcceptor(), 100));
        bill.setIssueDate(req.getIssueDate());
        bill.setDueDate(req.getDueDate());
        bill.setAmount(req.getAmount().setScale(4, RoundingMode.HALF_UP));
        bill.setStatus(FinBillReceivable.STATUS_RECEIVED);
        bill.setReceivedDate(req.getReceivedDate());
        bill.setSourceReceivableId(ar.getId());
        bill.setSourceReceivableNo(ar.getDocNo());
        bill.setRemark(trimTo(req.getRemark(), 500));
        bill.setDocNo(generateDocNo());
        billMapper.insert(bill);

        // 借 1121 / 贷 1122 并核销应收：走 ArapService 的票据通道，不自己拼凭证（§5-①）
        SettleRequest settle = new SettleRequest();
        settle.setAmount(bill.getAmount());
        settle.setSettleDate(bill.getReceivedDate());
        settle.setMethod(ArapService.METHOD_BILL);
        settle.setRemark("收票据 " + bill.getDocNo());
        ArapService.BillSettleResult result = arapService.settleWithBill("RECEIVE", ar.getId(), settle,
                bill.getDocNo());

        bill.setSettlementId(result.settlement().getId());
        bill.setSettleVoucherId(result.voucher() == null ? null : result.voucher().getId());
        bill.setSettleVoucherNo(result.voucher() == null ? null : result.voucher().getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 托收

    /** 托收：借 1002 / 贷 1121，终态 COLLECTED */
    @Transactional
    public FinBillReceivable collect(Long id, BillActionRequest req) {
        FinBillReceivable bill = requireActionable(id, "托收");
        LocalDate actionDate = actionDate(bill, req);
        BigDecimal amount = bill.getAmount();

        String summary = "票据托收 " + bill.getDocNo();
        VoucherPostRequest post = voucher(bill, actionDate, VoucherBizType.BILL_COLLECT, summary);
        post.setLines(List.of(
                line(summary, SUBJECT_BANK, amount, null),
                line(summary, SUBJECT_BILL, null, amount)));
        FinVoucher voucher = financeService.post(post);

        bill.setStatus(FinBillReceivable.STATUS_COLLECTED);
        bill.setActionDate(actionDate);
        bill.setActionVoucherId(voucher == null ? null : voucher.getId());
        bill.setActionVoucherNo(voucher == null ? null : voucher.getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 贴现

    /**
     * 贴现：借 1002（实收）+ 借 6604（贴现息）/ 贷 1121（票面）。
     * <p>行序照设计表排（坑 140）：先实收、再贴现息、最后票面；息为 0 时不加 6604 行（坑 35）。
     */
    @Transactional
    public FinBillReceivable discount(Long id, BillActionRequest req) {
        FinBillReceivable bill = requireActionable(id, "贴现");
        LocalDate actionDate = actionDate(bill, req);

        long days = ChronoUnit.DAYS.between(actionDate, bill.getDueDate());
        if (days <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票据已到期，不能贴现（请走托收）");
        }
        BigDecimal rate = req.getRate() == null ? BigDecimal.ZERO : req.getRate();
        if (rate.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "贴现率不能为负");
        }
        BigDecimal interest = bill.getAmount()
                .multiply(rate).divide(HUNDRED, 8, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(days))
                .divide(DAYS_BASE, 4, RoundingMode.HALF_UP);
        BigDecimal net = bill.getAmount().subtract(interest);
        if (net.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "贴现息 " + interest.toPlainString() + " 不小于票面，实收为 0 或负数");
        }

        String summary = "票据贴现 " + bill.getDocNo();
        VoucherPostRequest post = voucher(bill, actionDate, VoucherBizType.BILL_DISCOUNT, summary);
        List<VoucherPostRequest.Line> lines = new java.util.ArrayList<>();
        lines.add(line(summary, SUBJECT_BANK, net, null));
        if (interest.signum() > 0) {
            lines.add(line(summary + "（贴现息）", SUBJECT_FINANCE_EXP, interest, null));
        }
        lines.add(line(summary, SUBJECT_BILL, null, bill.getAmount()));
        post.setLines(lines);
        FinVoucher voucher = financeService.post(post);

        bill.setStatus(FinBillReceivable.STATUS_DISCOUNTED);
        bill.setActionDate(actionDate);
        bill.setDiscountRate(rate);
        bill.setDiscountDays((int) days);
        bill.setDiscountInterest(interest);
        bill.setNetAmount(net);
        bill.setActionVoucherId(voucher == null ? null : voucher.getId());
        bill.setActionVoucherNo(voucher == null ? null : voucher.getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 背书

    /** 背书抵付应付：借 2202 / 贷 1121（走核销通道），终态 ENDORSED */
    @Transactional
    public FinBillReceivable endorse(Long id, BillActionRequest req) {
        FinBillReceivable bill = requireActionable(id, "背书");
        if (req.getSupplierId() == null || req.getPayableId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "背书必须选供应商与应付单");
        }
        LocalDate actionDate = actionDate(bill, req);
        FinPayable ap = payableMapper.selectById(req.getPayableId());
        if (ap == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
        if (!ap.getSupplierId().equals(req.getSupplierId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "选中的应付单不属于该供应商");
        }
        BigDecimal unsettledAp = nvl(ap.getAmount()).subtract(nvl(ap.getSettledAmount()));
        if (unsettledAp.compareTo(bill.getAmount()) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "票面金额超过应付未结金额（剩余 " + unsettledAp.toPlainString()
                            + "），票据不能拆，请先调整应付或换一张票");
        }

        SettleRequest settle = new SettleRequest();
        settle.setAmount(bill.getAmount());
        settle.setSettleDate(actionDate);
        settle.setMethod(ArapService.METHOD_BILL);
        settle.setRemark("票据背书 " + bill.getDocNo());
        ArapService.BillSettleResult result = arapService.settleWithBill("PAY", ap.getId(), settle,
                bill.getDocNo());

        bill.setStatus(FinBillReceivable.STATUS_ENDORSED);
        bill.setActionDate(actionDate);
        bill.setEndorseSupplierId(req.getSupplierId());
        bill.setEndorsePayableId(ap.getId());
        bill.setEndorsePayableNo(ap.getDocNo());
        bill.setActionVoucherId(result.voucher() == null ? null : result.voucher().getId());
        bill.setActionVoucherNo(result.voucher() == null ? null : result.voucher().getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 拒付

    /**
     * 拒付 / 退票：借 1122 / 贷 1121，并新开一张 {@code BILL_DISHONOR} 应收。
     * <p><b>不回滚原应收</b>（它已核销掉了，回滚会让已核销记录消失，账龄就讲不清「钱什么时候又欠回来」）。
     * 新应收的到期日取<b>原应收的到期日</b>：票据本该在它之前回款，退票后这笔钱确实从那天起就欠着。
     */
    @Transactional
    public FinBillReceivable dishonor(Long id, BillActionRequest req) {
        FinBillReceivable bill = requireActionable(id, "拒付");
        String reason = trimTo(req.getReason(), 200);
        if (!StringUtils.hasText(reason)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "拒付原因必填：谁告知、凭什么");
        }
        LocalDate actionDate = actionDate(bill, req);
        BigDecimal amount = bill.getAmount();

        String summary = "票据拒付 " + bill.getDocNo();
        VoucherPostRequest post = voucher(bill, actionDate, VoucherBizType.BILL_DISHONOR, summary);
        post.setLines(List.of(
                line(summary, SUBJECT_AR, amount, null),
                line(summary, SUBJECT_BILL, null, amount)));
        FinVoucher voucher = financeService.post(post);

        // 新开应收：到期日沿原应收（D11），业务日期取拒绝日（账龄分档按它）
        FinReceivable origin = bill.getSourceReceivableId() == null
                ? null : receivableMapper.selectById(bill.getSourceReceivableId());
        ArapCreateRequest create = new ArapCreateRequest();
        create.setPartnerId(bill.getCustomerId());
        create.setBizType(BIZ_TYPE_DISHONOR);
        create.setBizId(bill.getId());
        create.setBizNo(bill.getDocNo());
        create.setAmount(amount);
        create.setDueDate(origin == null ? null : origin.getDueDate());
        create.setBizDate(actionDate);
        create.setRemark("票据拒付退回：" + reason);
        FinReceivable recreated = arapService.ensureReceivable(create);

        bill.setStatus(FinBillReceivable.STATUS_DISHONORED);
        bill.setActionDate(actionDate);
        bill.setDishonorReason(reason);
        bill.setDishonorReceivableId(recreated == null ? null : recreated.getId());
        bill.setDishonorReceivableNo(recreated == null ? null : recreated.getDocNo());
        bill.setActionVoucherId(voucher == null ? null : voucher.getId());
        bill.setActionVoucherNo(voucher == null ? null : voucher.getDocNo());
        requireUpdated(billMapper.updateById(bill), "票据");
        return bill;
    }

    // ------------------------------------------------------------------ 内部

    private void validateBasics(BillReceivableSaveRequest req) {
        if (req.getCustomerId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户必填");
        }
        String type = req.getBillType() == null ? "" : req.getBillType().trim().toUpperCase();
        if (!FinBillReceivable.TYPE_BANK_ACCEPT.equals(type)
                && !FinBillReceivable.TYPE_COMMERCIAL_ACCEPT.equals(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票据类型只能是 BANK_ACCEPT 银行承兑 / COMMERCIAL_ACCEPT 商业承兑");
        }
        if (!StringUtils.hasText(req.getBillNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票号必填");
        }
        Long same = billMapper.selectCount(new LambdaQueryWrapper<FinBillReceivable>()
                .eq(FinBillReceivable::getBillNo, req.getBillNo().trim()));
        if (same != null && same > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票号 " + req.getBillNo().trim() + " 已登记过");
        }
        if (!StringUtils.hasText(req.getDrawer())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出票人必填");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "票面金额必须大于 0");
        }
        if (req.getIssueDate() == null || req.getDueDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出票日与到期日必填");
        }
        if (!req.getDueDate().isAfter(req.getIssueDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "到期日必须晚于出票日");
        }
        if (req.getReceivedDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收票日必填");
        }
        if (req.getReceivedDate().isBefore(req.getIssueDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收票日不能早于出票日");
        }
        if (req.getReceivedDate().isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收票日不能晚于今天");
        }
        if (req.getReceivableId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "必须选择核销的应收单（票据不能无来源收票）");
        }
    }

    private FinReceivable requireReceivable(Long receivableId) {
        FinReceivable ar = receivableMapper.selectById(receivableId);
        if (ar == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");
        if (!"OPEN".equals(ar.getStatus()) && !"PARTIAL".equals(ar.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "应收单 " + ar.getDocNo() + " 已结清，不能再核销");
        }
        return ar;
    }

    private FinBillReceivable requireActionable(Long id, String action) {
        FinBillReceivable bill = billMapper.selectById(id);
        if (bill == null) throw new BusinessException(ErrorCode.NOT_FOUND, "票据不存在");
        if (!bill.isActionable()) {
            // 文案按当前状态分开写（坑 18）：统一说「不允许处理」用户没法处置
            String label = switch (bill.getStatus()) {
                case FinBillReceivable.STATUS_COLLECTED -> "已托收";
                case FinBillReceivable.STATUS_DISCOUNTED -> "已贴现";
                case FinBillReceivable.STATUS_ENDORSED -> "已背书";
                case FinBillReceivable.STATUS_DISHONORED -> "已拒付";
                default -> bill.getStatus();
            };
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "票据 " + bill.getDocNo() + " " + label + "，不能再次" + action);
        }
        return bill;
    }

    private LocalDate actionDate(FinBillReceivable bill, BillActionRequest req) {
        LocalDate date = req == null || req.getActionDate() == null ? LocalDate.now() : req.getActionDate();
        if (date.isBefore(bill.getReceivedDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "动作日不能早于收票日");
        }
        if (date.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "动作日不能晚于今天");
        }
        return date;
    }

    private VoucherPostRequest voucher(FinBillReceivable bill, LocalDate date, VoucherBizType type, String summary) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(type.name());
        req.setBizId(bill.getId());
        req.setBizNo(bill.getDocNo());
        req.setVoucherDate(date);
        req.setRemark(summary + "，票号 " + bill.getBillNo()
                + (StringUtils.hasText(bill.getCustomerName()) ? "，客户 " + bill.getCustomerName() : ""));
        return req;
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    private BigDecimal unsettled(FinReceivable ar) {
        return nvl(ar.getAmount()).subtract(nvl(ar.getSettledAmount()));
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

    /** 单号：BR + yyyyMMdd + 3 位流水，查最大号含已删除（坑 17） */
    private String generateDocNo() {
        String prefix = "BR" + LocalDate.now().format(DOC_DATE_FMT) + "-";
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
