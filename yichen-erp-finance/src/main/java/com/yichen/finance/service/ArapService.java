package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.dto.ProfitReportRow;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 应收应付服务：业务审核时自动生成往来、部分/全额核销（同步记账）、经营利润报表
 * <p>核销记账口径见 docs/settlement-voucher-design.md
 */
@Service
@RequiredArgsConstructor
public class ArapService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 结算科目：现金 / 银行（OTHER 暂按银行处理，见设计文档 C3） */
    private static final String SUBJECT_CASH = "1001";
    private static final String SUBJECT_BANK = "1002";
    private static final String SUBJECT_AR = "1122";
    private static final String SUBJECT_AP = "2202";

    /** 收款 / 付款凭证类型：方向是报表与审计的第一分类位，特意分成两个值 */
    public static final String BIZ_TYPE_RECEIPT = "RECEIPT";
    public static final String BIZ_TYPE_PAYMENT = "PAYMENT";
    /**
     * 核销冲销凭证：作废一笔核销时出的红字反向凭证，bizId = 核销单 id。
     * <p>不与 RECEIPT/PAYMENT 混用同一个 bizType，否则「一正一反」查询时分不清谁冲谁
     * （见 docs/settlement-reversal-design.md §5-Q6）
     */
    public static final String BIZ_TYPE_SETTLE_REVERSAL = "SETTLE_REVERSAL";

    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinSettlementMapper settlementMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper voucherLineMapper;
    private final FinanceService financeService;

    /** 销售出库审核后生成应收（幂等） */
    @Transactional
    public FinReceivable ensureReceivable(ArapCreateRequest req) {
        FinReceivable existing = receivableMapper.selectOne(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, req.getBizType())
                .eq(FinReceivable::getBizId, req.getBizId())
                .last("LIMIT 1"));
        if (existing != null) return existing;
        if (req.getPartnerId() == null || req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "应收客户或金额无效");
        }
        FinReceivable ar = new FinReceivable();
        ar.setCustomerId(req.getPartnerId());
        ar.setBizType(req.getBizType());
        ar.setBizId(req.getBizId());
        ar.setBizNo(req.getBizNo());
        ar.setAmount(req.getAmount().setScale(4, RoundingMode.HALF_UP));
        ar.setSettledAmount(BigDecimal.ZERO);
        ar.setInvoicedAmount(BigDecimal.ZERO);
        ar.setDueDate(req.getDueDate());
        // 账龄基准日：优先业务单据日期，缺省用当天（M50）
        ar.setBizDate(req.getBizDate() != null ? req.getBizDate() : LocalDate.now());
        ar.setStatus("OPEN");
        ar.setRemark(req.getRemark());
        ar.setDocNo(nextDocNo("YS", receivableMapper.selectList(null)));
        receivableMapper.insert(ar);
        return ar;
    }

    /** 采购入库审核后生成应付（幂等） */
    @Transactional
    public FinPayable ensurePayable(ArapCreateRequest req) {
        FinPayable existing = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, req.getBizType())
                .eq(FinPayable::getBizId, req.getBizId())
                .last("LIMIT 1"));
        if (existing != null) return existing;
        if (req.getPartnerId() == null || req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "应付供应商或金额无效");
        }
        FinPayable ap = new FinPayable();
        ap.setSupplierId(req.getPartnerId());
        ap.setBizType(req.getBizType());
        ap.setBizId(req.getBizId());
        ap.setBizNo(req.getBizNo());
        ap.setAmount(req.getAmount().setScale(4, RoundingMode.HALF_UP));
        ap.setSettledAmount(BigDecimal.ZERO);
        ap.setInvoicedAmount(BigDecimal.ZERO);
        ap.setDueDate(req.getDueDate());
        // 账龄基准日：优先业务单据日期，缺省用当天（M50）
        ap.setBizDate(req.getBizDate() != null ? req.getBizDate() : LocalDate.now());
        ap.setStatus("OPEN");
        ap.setRemark(req.getRemark());
        ap.setDocNo(nextDocNo("YF", payableMapper.selectList(null)));
        payableMapper.insert(ap);
        return ap;
    }

    /**
     * 冲减应付（M43 采购退货）：把某一笔业务已生成的应付金额减掉，守卫「已核销 + 已开票」。
     *
     * <p>为什么冲原行而不是生成一条负向应付：核销入口 {@code settle} 断言「核销额 ≤ amount − settled」、
     * 账龄分档、status 三处都按正数金额写死，负 amount 要全改一遍；冲原行则<b>行数不变、口径零改动</b>。
     * 台账上多一行负数还会让核销界面误操作。</p>
     *
     * <p>可冲减额 = {@code amount − settled − invoiced}：已开票的部分要退得先红冲发票，
     * 已核销的部分要退得先反核销（本系统没有反核销动作，所以直接拦住）。</p>
     *
     * @return 实际冲减的应付行；没有应付行时返回 {@code null}（入库金额为 0 的单据不会有应付）
     */
    @Transactional
    public FinPayable reducePayable(String bizType, Long bizId, BigDecimal amount, String remark) {
        if (amount == null || amount.signum() <= 0) return null;
        FinPayable ap = payableMapper.selectOne(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, bizType)
                .eq(FinPayable::getBizId, bizId)
                .last("LIMIT 1"));
        if (ap == null) return null;
        BigDecimal total = nz(ap.getAmount());
        BigDecimal settled = nz(ap.getSettledAmount());
        BigDecimal invoiced = nz(ap.getInvoicedAmount());
        BigDecimal available = total.subtract(settled).subtract(invoiced);
        if (amount.compareTo(available) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该笔应付已核销 " + settled.stripTrailingZeros().toPlainString()
                            + "、已开票 " + invoiced.stripTrailingZeros().toPlainString()
                            + "，可冲减金额只剩 " + available.stripTrailingZeros().toPlainString()
                            + "（需先红冲发票或反核销）");
        }
        BigDecimal newAmount = total.subtract(amount);
        ap.setAmount(newAmount.setScale(4, RoundingMode.HALF_UP));
        ap.setStatus(newAmount.subtract(settled).signum() <= 0
                ? "SETTLED" : (settled.signum() > 0 ? "PARTIAL" : "OPEN"));
        ap.setRemark(StringUtils.hasText(ap.getRemark())
                ? ap.getRemark() + "；" + remark : remark);
        payableMapper.updateById(ap);
        return ap;
    }

    /**
     * 冲减应收（M44 销售退货）：把某一笔业务已生成的应收金额减掉，守卫「已核销 + 已开票」。
     *
     * <p>{@link #reducePayable} 的镜像，理由同它：冲原行而不是插负向应收，核销入口、账龄分档、
     * status 三处都按正数金额写死，冲原行能让行数与口径都不动。</p>
     *
     * <p>可冲减额 = {@code amount − settled − invoiced}：已开票的要退得先红冲发票，
     * 已核销的要退得先反核销（本系统没有反核销动作，所以直接拦住并点名）。</p>
     *
     * @return 实际冲减的应收行；没有应收行时返回 {@code null}（出库金额为 0 的单据不会有应收）
     */
    @Transactional
    public FinReceivable reduceReceivable(String bizType, Long bizId, BigDecimal amount, String remark) {
        if (amount == null || amount.signum() <= 0) return null;
        FinReceivable ar = receivableMapper.selectOne(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getBizType, bizType)
                .eq(FinReceivable::getBizId, bizId)
                .last("LIMIT 1"));
        if (ar == null) return null;
        BigDecimal total = nz(ar.getAmount());
        BigDecimal settled = nz(ar.getSettledAmount());
        BigDecimal invoiced = nz(ar.getInvoicedAmount());
        BigDecimal available = total.subtract(settled).subtract(invoiced);
        if (amount.compareTo(available) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该笔应收已核销 " + settled.stripTrailingZeros().toPlainString()
                            + "、已开票 " + invoiced.stripTrailingZeros().toPlainString()
                            + "，可冲减金额只剩 " + available.stripTrailingZeros().toPlainString()
                            + "（需先红冲发票或反核销）");
        }
        BigDecimal newAmount = total.subtract(amount);
        ar.setAmount(newAmount.setScale(4, RoundingMode.HALF_UP));
        ar.setStatus(newAmount.subtract(settled).signum() <= 0
                ? "SETTLED" : (settled.signum() > 0 ? "PARTIAL" : "OPEN"));
        ar.setRemark(StringUtils.hasText(ar.getRemark())
                ? ar.getRemark() + "；" + remark : remark);
        receivableMapper.updateById(ar);
        return ar;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    public IPage<FinReceivable> receivables(long pageNum, long pageSize, Long customerId, String status, String keyword) {
        LambdaQueryWrapper<FinReceivable> wrapper = new LambdaQueryWrapper<>();
        if (customerId != null) wrapper.eq(FinReceivable::getCustomerId, customerId);
        if (StringUtils.hasText(status)) wrapper.eq(FinReceivable::getStatus, status);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinReceivable::getDocNo, keyword).or().like(FinReceivable::getBizNo, keyword));
        }
        wrapper.orderByDesc(FinReceivable::getCreatedTime);
        return receivableMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public IPage<FinPayable> payables(long pageNum, long pageSize, Long supplierId, String status, String keyword) {
        LambdaQueryWrapper<FinPayable> wrapper = new LambdaQueryWrapper<>();
        if (supplierId != null) wrapper.eq(FinPayable::getSupplierId, supplierId);
        if (StringUtils.hasText(status)) wrapper.eq(FinPayable::getStatus, status);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinPayable::getDocNo, keyword).or().like(FinPayable::getBizNo, keyword));
        }
        wrapper.orderByDesc(FinPayable::getCreatedTime);
        return payableMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 核销：支持部分/全额，超额抛 10001；每次核销写流水，并**同一事务内记账**。
     * <p>记账失败（含核销日期落在已关账期间 → 30004）整笔回滚：应收应付金额不变、流水不留行。
     * 这条是硬约束——允许「核销成功但没记账」正是 M36 发现账实不符的成因。
     */
    @Transactional
    public void settle(String type, Long id, SettleRequest req) {
        if (!"RECEIVE".equalsIgnoreCase(type) && !"PAY".equalsIgnoreCase(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "核销类型只能是 RECEIVE 或 PAY");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "核销金额必须大于 0");
        }
        // 结算方式先校验（非法值在这里就拒，不必等记账时才失败）
        String cashSubject = settleSubject(req.getMethod());
        BigDecimal amount = req.getAmount().setScale(4, RoundingMode.HALF_UP);
        BigDecimal settled;
        BigDecimal total;
        String docNo;
        if ("RECEIVE".equalsIgnoreCase(type)) {
            FinReceivable ar = receivableMapper.selectById(id);
            if (ar == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");
            total = ar.getAmount() == null ? BigDecimal.ZERO : ar.getAmount();
            settled = ar.getSettledAmount() == null ? BigDecimal.ZERO : ar.getSettledAmount();
            if (amount.compareTo(total.subtract(settled)) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "核销金额超过未结金额（剩余 " + total.subtract(settled).toPlainString() + "）");
            }
            BigDecimal newSettled = settled.add(amount);
            ar.setSettledAmount(newSettled);
            ar.setStatus(newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL");
            receivableMapper.updateById(ar);
            docNo = ar.getDocNo();
        } else {
            FinPayable ap = payableMapper.selectById(id);
            if (ap == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
            total = ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount();
            settled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
            if (amount.compareTo(total.subtract(settled)) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "核销金额超过未结金额（剩余 " + total.subtract(settled).toPlainString() + "）");
            }
            BigDecimal newSettled = settled.add(amount);
            ap.setSettledAmount(newSettled);
            ap.setStatus(newSettled.compareTo(total) >= 0 ? "SETTLED" : "PARTIAL");
            payableMapper.updateById(ap);
            docNo = ap.getDocNo();
        }

        FinSettlement record = new FinSettlement();
        record.setSettleType(type.toUpperCase());
        record.setTargetId(id);
        record.setAmount(amount);
        record.setSettleDate(req.getSettleDate() != null ? req.getSettleDate() : LocalDate.now());
        record.setMethod(StringUtils.hasText(req.getMethod()) ? req.getMethod() : "OTHER");
        record.setStatus("NORMAL");
        record.setRemark((StringUtils.hasText(req.getRemark()) ? req.getRemark() + " / " : "") + docNo);
        record.setDocNo(nextSettlementDocNo());
        settlementMapper.insert(record);
        // 记账与核销同事务：记账失败（含期间已关账）整笔回滚，绝不允许「核销了但没记账」
        postVoucherForSettlement(record, docNo, cashSubject);
    }

    /**
     * 作废一笔核销：红冲凭证 + 回退应收应付 + 状态置 REVERSED，三者同一事务。
     * <p>三条硬约束见 docs/settlement-reversal-design.md §5：
     * ① <b>不 void 原凭证</b>，另出反向凭证——原核销常落在已关账月份，void 要求原日期期间开放，物理上冲不了；
     * 且 void 会让凭证从账页消失，不符合留痕规范。
     * ② <b>红冲日期取今天</b>，与原核销日期无关（红冲是「今天记一笔反向分录」，不是撤销历史）。
     * ③ 三个写操作同事务，任一失败整笔回滚——不允许「凭证红冲了、应收还显示已核销」。
     */
    @Transactional
    public void reverseSettlement(Long id) {
        FinSettlement s = settlementMapper.selectById(id);
        if (s == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "核销记录不存在");
        }
        if (!FinSettlement.STATUS_NORMAL.equals(s.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该核销已作废，请勿重复操作");
        }
        BigDecimal amount = s.getAmount() == null ? BigDecimal.ZERO : s.getAmount();
        if (amount.signum() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "核销金额不大于 0，无需作废");
        }
        boolean receive = "RECEIVE".equals(s.getSettleType());

        // 原凭证必须仍为 POSTED：已被手工冲销的凭证在账簿里已经消失，再回退应收就是双重否定
        FinVoucher origin = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, receive ? BIZ_TYPE_RECEIPT : BIZ_TYPE_PAYMENT)
                .eq(FinVoucher::getBizId, s.getId())
                .last("LIMIT 1"));
        if (origin == null || !"POSTED".equals(origin.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "原核销凭证已冲销或未记账，无法作废该核销");
        }

        String targetDocNo = revertTarget(s, amount, receive);

        // 红冲凭证：科目与原凭证完全对称，结算科目取原核销的 method（不能用当天默认）
        postReversalVoucher(s, amount, receive, targetDocNo, origin.getDocNo());

        // 状态最后置：前面任一步失败都会整笔回滚，状态仍是 NORMAL
        s.setStatus(FinSettlement.STATUS_REVERSED);
        // 作废日期与状态同一次 update 写入：账龄表的时点重放靠它判断「当时是否已作废」（M50）
        s.setReversedDate(LocalDate.now());
        requireUpdated(settlementMapper.updateById(s), "核销记录");
    }

    /** 回退应收/应付的已核销金额与状态，返回被核销单号 */
    private String revertTarget(FinSettlement s, BigDecimal amount, boolean receive) {
        if (receive) {
            FinReceivable ar = receivableMapper.selectById(s.getTargetId());
            if (ar == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");
            }
            ar.setSettledAmount(reverted(ar.getSettledAmount(), amount, ar.getDocNo()));
            ar.setStatus(revertedStatus(ar.getSettledAmount(), ar.getAmount()));
            requireUpdated(receivableMapper.updateById(ar), "应收单");
            return ar.getDocNo();
        }
        FinPayable ap = payableMapper.selectById(s.getTargetId());
        if (ap == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
        }
        ap.setSettledAmount(reverted(ap.getSettledAmount(), amount, ap.getDocNo()));
        ap.setStatus(revertedStatus(ap.getSettledAmount(), ap.getAmount()));
        requireUpdated(payableMapper.updateById(ap), "应付单");
        return ap.getDocNo();
    }

    /** 回退后的已核销金额；不允许打成负数（现状下不会发生，防御性校验，见 §9-Q12） */
    private BigDecimal reverted(BigDecimal settled, BigDecimal amount, String docNo) {
        BigDecimal base = settled == null ? BigDecimal.ZERO : settled;
        BigDecimal result = base.subtract(amount);
        if (result.signum() < 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "回退后已核销金额为负（" + docNo + "），请检查数据一致性");
        }
        return result;
    }

    /** 回退后的单据状态：0 → OPEN、满额 → SETTLED、其余 PARTIAL */
    private String revertedStatus(BigDecimal settled, BigDecimal total) {
        BigDecimal s = settled == null ? BigDecimal.ZERO : settled;
        BigDecimal t = total == null ? BigDecimal.ZERO : total;
        if (s.signum() == 0) {
            return "OPEN";
        }
        return s.compareTo(t) >= 0 ? "SETTLED" : "PARTIAL";
    }

    /** 乐观锁：updateById 更新 0 行**不抛异常**，必须自己检查（见 §9-Q8） */
    private void requireUpdated(int rows, String label) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, label + "已被他人修改，请刷新重试");
        }
    }

    /** 红冲凭证：借贷与原核销凭证完全反向，日期取今天 */
    private void postReversalVoucher(FinSettlement s, BigDecimal amount, boolean receive,
                                     String targetDocNo, String originVoucherDocNo) {
        String cashSubject = settleSubject(s.getMethod());
        String summary = (receive ? "收款核销冲销 " : "付款核销冲销 ")
                + (StringUtils.hasText(targetDocNo) ? targetDocNo : s.getDocNo());
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_TYPE_SETTLE_REVERSAL);
        req.setBizId(s.getId());
        req.setBizNo(s.getDocNo());
        // 红冲日期取今天：原核销日期所在期间可能已关账（与 M37 补账「取原核销日期」刻意相反）
        req.setVoucherDate(LocalDate.now());
        req.setRemark((receive ? "收款冲销 " : "付款冲销 ") + s.getDocNo()
                + (StringUtils.hasText(targetDocNo) ? " ← " + targetDocNo : "")
                + "，红冲原凭证 " + originVoucherDocNo);
        req.setLines(receive
                // 借 应收账款（冲掉原「贷 1122」）
                ? List.of(voucherLine(summary, SUBJECT_AR, amount, null),
                          // 贷 库存现金/银行存款（冲掉原「借 1001/1002」）
                          voucherLine(summary, cashSubject, null, amount))
                // 借 库存现金/银行存款（冲掉原「贷 1001/1002」）
                : List.of(voucherLine(summary, cashSubject, amount, null),
                          // 贷 应付账款（冲掉原「借 2202」）
                          voucherLine(summary, SUBJECT_AP, null, amount)));
        financeService.post(req);
    }

    public List<FinSettlement> settlements(String settleType, Long targetId) {
        LambdaQueryWrapper<FinSettlement> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(settleType)) wrapper.eq(FinSettlement::getSettleType, settleType.toUpperCase());
        if (targetId != null) wrapper.eq(FinSettlement::getTargetId, targetId);
        wrapper.orderByDesc(FinSettlement::getCreatedTime);
        List<FinSettlement> rows = settlementMapper.selectList(wrapper);
        fillVoucherInfo(rows);
        return rows;
    }

    /**
     * 历史核销补账：把「有核销流水但没有凭证」的老数据补上。
     * <p>逐条独立提交，单条失败不影响其余；已关账期间单独计数（需人先反关账再重跑）。
     * 凭证日期取**原核销日期**，不用今天——否则账期错位不可逆。见设计文档 §C5
     */
    public BackfillResult backfillSettlementVouchers() {
        List<FinSettlement> all = settlementMapper.selectList(
                new LambdaQueryWrapper<FinSettlement>().eq(FinSettlement::getStatus, "NORMAL"));
        BackfillResult result = new BackfillResult();
        result.setTotal(all.size());
        if (all.isEmpty()) {
            return result;
        }
        Set<Long> receiptDone = new HashSet<>();
        Set<Long> paymentDone = new HashSet<>();
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, BIZ_TYPE_RECEIPT, BIZ_TYPE_PAYMENT))) {
            if (BIZ_TYPE_RECEIPT.equals(v.getBizType())) {
                receiptDone.add(v.getBizId());
            } else {
                paymentDone.add(v.getBizId());
            }
        }
        Map<Long, String> targetDocNos = loadTargetDocNos(all);
        for (FinSettlement s : all) {
            boolean receive = "RECEIVE".equals(s.getSettleType());
            if ((receive ? receiptDone : paymentDone).contains(s.getId())) {
                result.setExisted(result.getExisted() + 1);
                continue;
            }
            try {
                postVoucherForSettlement(s, targetDocNos.get(s.getTargetId()), settleSubject(s.getMethod()));
                result.setPosted(result.getPosted() + 1);
            } catch (BusinessException e) {
                if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                    result.setSkippedPeriodClosed(result.getSkippedPeriodClosed() + 1);
                } else {
                    result.setFailed(result.getFailed() + 1);
                    result.getMessages().add(s.getDocNo() + "：" + e.getMessage());
                }
            }
        }
        return result;
    }

    /** 一张核销单一张凭证：bizType 区分收/付，bizId = 核销单 id（靠 uk_fin_voucher_biz 与 post 的幂等兜重复） */
    private void postVoucherForSettlement(FinSettlement s, String targetDocNo, String cashSubject) {
        boolean receive = "RECEIVE".equals(s.getSettleType());
        String summary = (receive ? "收款核销 " : "付款核销 ")
                + (StringUtils.hasText(targetDocNo) ? targetDocNo : s.getDocNo());
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(receive ? BIZ_TYPE_RECEIPT : BIZ_TYPE_PAYMENT);
        req.setBizId(s.getId());
        req.setBizNo(s.getDocNo());
        req.setVoucherDate(s.getSettleDate() != null ? s.getSettleDate() : LocalDate.now());
        req.setRemark((receive ? "收款 " : "付款 ") + s.getDocNo()
                + (StringUtils.hasText(targetDocNo) ? " → " + targetDocNo : "")
                + "，结算方式 " + s.getMethod());
        req.setLines(receive
                // 借 库存现金/银行存款
                ? List.of(voucherLine(summary, cashSubject, s.getAmount(), null),
                          // 贷 应收账款
                          voucherLine(summary, SUBJECT_AR, null, s.getAmount()))
                // 借 应付账款
                : List.of(voucherLine(summary, SUBJECT_AP, s.getAmount(), null),
                          // 贷 库存现金/银行存款
                          voucherLine(summary, cashSubject, null, s.getAmount())));
        financeService.post(req);
    }

    private VoucherPostRequest.Line voucherLine(String summary, String subjectCode,
                                                BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSummary(summary);
        line.setSubjectCode(subjectCode);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    /**
     * 结算方式 → 结算科目。OTHER 暂时按银行存款处理：票据/第三方支付要先有 1121 / 1012 等科目
     * 与结算方式主数据，本项目还没有（见设计文档 §C3，不要当 bug 改）
     */
    private String settleSubject(String method) {
        String m = method == null ? "OTHER" : method.trim().toUpperCase();
        return switch (m) {
            case "CASH" -> SUBJECT_CASH;
            case "BANK", "OTHER" -> SUBJECT_BANK;
            default -> throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "结算方式只能是 CASH / BANK / OTHER，当前：" + method);
        };
    }

    /** 核销单 → 被核销的应收/应付单号，批量取（不做 N+1） */
    private Map<Long, String> loadTargetDocNos(List<FinSettlement> rows) {
        Set<Long> arIds = new HashSet<>();
        Set<Long> apIds = new HashSet<>();
        for (FinSettlement s : rows) {
            if ("RECEIVE".equals(s.getSettleType())) {
                arIds.add(s.getTargetId());
            } else {
                apIds.add(s.getTargetId());
            }
        }
        Map<Long, String> map = new HashMap<>();
        if (!arIds.isEmpty()) {
            for (FinReceivable ar : receivableMapper.selectBatchIds(arIds)) {
                map.put(ar.getId(), ar.getDocNo());
            }
        }
        if (!apIds.isEmpty()) {
            for (FinPayable ap : payableMapper.selectBatchIds(apIds)) {
                map.put(ap.getId(), ap.getDocNo());
            }
        }
        return map;
    }

    /** 回填展示字段：一次查全部收付款 + 核销冲销凭证，不做 N+1 */
    private void fillVoucherInfo(List<FinSettlement> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Set<Long> ids = rows.stream().map(FinSettlement::getId).collect(Collectors.toSet());
        Map<String, FinVoucher> byBiz = new HashMap<>();
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, BIZ_TYPE_RECEIPT, BIZ_TYPE_PAYMENT, BIZ_TYPE_SETTLE_REVERSAL)
                .in(FinVoucher::getBizId, ids))) {
            byBiz.put(v.getBizType() + ":" + v.getBizId(), v);
        }
        for (FinSettlement s : rows) {
            FinVoucher v = byBiz.get(("RECEIVE".equals(s.getSettleType()) ? BIZ_TYPE_RECEIPT : BIZ_TYPE_PAYMENT)
                    + ":" + s.getId());
            if (v != null) {
                s.setVoucherDocNo(v.getDocNo());
                s.setVoucherStatus(v.getStatus());
            }
            // 已作废的核销：把红冲凭证号也带出来，「一正一反」两列都看得到（见 §9-Q11）
            FinVoucher rv = byBiz.get(BIZ_TYPE_SETTLE_REVERSAL + ":" + s.getId());
            if (rv != null) {
                s.setReversalDocNo(rv.getDocNo());
            }
        }
    }

    /**
     * 经营利润报表：收入(6001 贷方) - 成本(6401 借方)，仅统计 POSTED 凭证。
     * <p><b>必须排除期末结转凭证</b>：结转凭证借方冲 6001、贷方冲 6401，若不排除，结转一次收入与成本同时归零
     * （见 docs/profit-transfer-design.md §3-C6）。4103 本年利润不受此影响，它本来就只由结转产生。
     */
    public ProfitReportRow profitReport(LocalDate from, LocalDate to) {
        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        vw.ne(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING);
        if (from != null) vw.ge(FinVoucher::getVoucherDate, from);
        if (to != null) vw.le(FinVoucher::getVoucherDate, to);
        List<FinVoucher> vouchers = voucherMapper.selectList(vw);
        ProfitReportRow row = new ProfitReportRow();
        if (vouchers.isEmpty()) return row;
        List<Long> ids = vouchers.stream().map(FinVoucher::getId).collect(Collectors.toList());
        List<FinVoucherLine> lines = voucherLineMapper.selectList(
                new LambdaQueryWrapper<FinVoucherLine>().in(FinVoucherLine::getVoucherId, ids));
        BigDecimal revenue = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
        for (FinVoucherLine line : lines) {
            if ("6001".equals(line.getSubjectCode())) {
                revenue = revenue.add(line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount())
                        .subtract(line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount());
            } else if ("6401".equals(line.getSubjectCode())) {
                cost = cost.add(line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount())
                        .subtract(line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount());
            }
        }
        row.setRevenue(revenue.setScale(4, RoundingMode.HALF_UP));
        row.setCost(cost.setScale(4, RoundingMode.HALF_UP));
        row.setGrossProfit(revenue.subtract(cost).setScale(4, RoundingMode.HALF_UP));
        row.setMargin(revenue.signum() == 0 ? BigDecimal.ZERO
                : revenue.subtract(cost).multiply(BigDecimal.valueOf(100))
                        .divide(revenue, 2, RoundingMode.HALF_UP));
        // 本年利润：截至期末的 4103 贷方净额（结转过账后即有值）
        row.setYearProfit(subjectNetCredit("4103", to));
        return row;
    }

    /** 指定科目截至 to 的贷方净额（Σ贷 − Σ借），只算 POSTED 凭证；不排除结转凭证 */
    private BigDecimal subjectNetCredit(String subjectCode, LocalDate to) {
        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        if (to != null) vw.le(FinVoucher::getVoucherDate, to);
        List<FinVoucher> vouchers = voucherMapper.selectList(vw);
        if (vouchers.isEmpty()) {
            return BigDecimal.ZERO;
        }
        List<Long> ids = vouchers.stream().map(FinVoucher::getId).collect(Collectors.toList());
        BigDecimal net = BigDecimal.ZERO;
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(i + 500, ids.size()));
            List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                    .in(FinVoucherLine::getVoucherId, chunk)
                    .eq(FinVoucherLine::getSubjectCode, subjectCode));
            for (FinVoucherLine line : lines) {
                net = net.add(line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount())
                        .subtract(line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount());
            }
        }
        return net;
    }

    /** 单据号：prefix + yyyyMMdd + 3 位流水（全表扫描取最大值，MVP 足够） */
    private String nextDocNo(String prefix, List<?> rows) {
        String date = LocalDate.now().format(DOC_DATE_FMT);
        String p = prefix + date + "-";
        int seq = 1;
        for (Object row : rows) {
            String docNo = null;
            if (row instanceof FinReceivable) docNo = ((FinReceivable) row).getDocNo();
            else if (row instanceof FinPayable) docNo = ((FinPayable) row).getDocNo();
            if (docNo != null && docNo.startsWith(p)) {
                try {
                    seq = Math.max(seq, Integer.parseInt(docNo.substring(p.length())) + 1);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return p + String.format("%03d", seq);
    }

    private String nextSettlementDocNo() {
        String p = "HX" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        FinSettlement max = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                .likeRight(FinSettlement::getDocNo, p)
                .orderByDesc(FinSettlement::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(p.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return p + String.format("%03d", seq);
    }
}
