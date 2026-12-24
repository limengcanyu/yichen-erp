package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.dto.PrepaymentAppliedLine;
import com.yichen.finance.dto.PrepaymentApplyRequest;
import com.yichen.finance.dto.PrepaymentBalanceRow;
import com.yichen.finance.dto.PrepaymentSaveRequest;
import com.yichen.finance.dto.PrepaymentView;
import com.yichen.finance.dto.SettleRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinPrepayment;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinPrepaymentMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 预付款（M64）：付给供应商、当时还没有应付可挂的钱；之后可分批冲抵该供应商的应付。
 *
 * <p>四条不可妥协的口径（见 docs/prepayment-design.md §3）：
 * <ol>
 *   <li><b>不让应付变负</b>（D1）：预付单独立成表，不写「负应付」——否则账龄/额度/未清项三处口径同时失效；</li>
 *   <li><b>冲抵复用核销流水</b>（D2）：写 {@code fin_settlement(method=PREPAY)}，于是「已付」口径、时点重放、
 *       作废链路三处零改动，结算页不会冒出第 5 个数；</li>
 *   <li><b>作废分两层</b>（D5）：未冲抵可作废（反向凭证，日期取今天）；已冲抵必须先作废冲抵；</li>
 *   <li><b>关联委外单只追溯</b>（D7）：不限制「只能冲这张单的应付」，否则「钱给 A 单、货到 B 单」变死局。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class PrepaymentService {

    private static final String SUBJECT_PREPAY = "1123";
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 登记预付的凭证类型（bizId = 预付单 id） */
    public static final String BIZ_TYPE_PREPAYMENT = "PREPAYMENT";
    /** 作废预付的凭证类型：单独一个 bizType，靠 uk_fin_voucher_biz 保证一单一凭证 */
    public static final String BIZ_TYPE_PREPAYMENT_REVERSAL = "PREPAYMENT_REVERSAL";

    private final FinPrepaymentMapper prepaymentMapper;
    private final FinSettlementMapper settlementMapper;
    private final FinPayableMapper payableMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinanceService financeService;
    private final ArapService arapService;
    /**
     * 供应商目录（common SPI，base 模块实现）：用来校验「供应商存在」并回填名称。
     * <p>坑 53：多实现时 {@code getIfAvailable()} 会抛异常，必须 {@code orderedStream()} 取第一个。
     */
    private final ObjectProvider<PartnerDirectory> directoryProvider;

    // ------------------------------------------------------------------ 登记 / 查询

    /** 登记一笔预付：保存即记账（借 1123 / 贷 1001|1002），失败整笔回滚 */
    @Transactional
    public FinPrepayment create(PrepaymentSaveRequest req) {
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择供应商");
        }
        if (!supplierExists(req.getSupplierId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "供应商不存在或已停用");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "预付金额必须大于 0");
        }
        BigDecimal amount = req.getAmount().setScale(4, RoundingMode.HALF_UP);
        LocalDate prepayDate = req.getPrepayDate() != null ? req.getPrepayDate() : LocalDate.now();
        // 结算方式先校验：非法值在这里就拒，不必等记账时才发现
        String cashSubject = arapService.settleSubject(req.getMethod());
        if (SUBJECT_PREPAY.equals(cashSubject)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "预付款方式只能是现金或银行转账");
        }

        FinPrepayment pp = new FinPrepayment();
        pp.setSupplierId(req.getSupplierId());
        pp.setPrepayDate(prepayDate);
        pp.setAmount(amount);
        pp.setAppliedAmount(BigDecimal.ZERO);
        pp.setMethod(StringUtils.hasText(req.getMethod()) ? req.getMethod().trim().toUpperCase() : "BANK");
        pp.setBizType(StringUtils.hasText(req.getBizType()) ? req.getBizType() : null);
        pp.setBizId(req.getBizId());
        pp.setBizNo(req.getBizNo());
        pp.setStatus(FinPrepayment.STATUS_OPEN);
        pp.setRemark(req.getRemark());
        pp.setDocNo(nextDocNo(prepayDate));
        prepaymentMapper.insert(pp);

        // 登记即记账：借 1123 预付账款 / 贷 库存现金|银行存款
        String summary = "预付货款 " + pp.getDocNo();
        VoucherPostRequest voucher = new VoucherPostRequest();
        voucher.setBizType(BIZ_TYPE_PREPAYMENT);
        voucher.setBizId(pp.getId());
        voucher.setBizNo(pp.getDocNo());
        voucher.setVoucherDate(prepayDate);
        voucher.setRemark("预付 " + pp.getDocNo()
                + (StringUtils.hasText(pp.getBizNo()) ? "（" + pp.getBizNo() + "）" : "")
                + "，方式 " + pp.getMethod());
        voucher.setLines(List.of(
                line(summary, SUBJECT_PREPAY, amount, null),
                line(summary, cashSubject, null, amount)));
        financeService.post(voucher);
        return pp;
    }

    public IPage<FinPrepayment> page(long pageNum, long pageSize, Long supplierId, String status,
                                     String keyword, LocalDate from, LocalDate to) {
        LambdaQueryWrapper<FinPrepayment> wrapper = new LambdaQueryWrapper<>();
        if (supplierId != null) wrapper.eq(FinPrepayment::getSupplierId, supplierId);
        if (StringUtils.hasText(status)) wrapper.eq(FinPrepayment::getStatus, status.trim().toUpperCase());
        if (from != null) wrapper.ge(FinPrepayment::getPrepayDate, from);
        if (to != null) wrapper.le(FinPrepayment::getPrepayDate, to);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinPrepayment::getDocNo, keyword).or().like(FinPrepayment::getBizNo, keyword));
        }
        wrapper.orderByDesc(FinPrepayment::getPrepayDate).orderByDesc(FinPrepayment::getCreatedTime);
        IPage<FinPrepayment> page = prepaymentMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillSupplierNames(page.getRecords());
        return page;
    }

    /** 详情：单据 + 冲抵记录 + 该供应商未结应付（供冲抵弹窗选） */
    public PrepaymentView detail(Long id) {
        FinPrepayment pp = require(id);
        fillSupplierNames(List.of(pp));
        PrepaymentView view = new PrepaymentView();
        view.setPrepayment(pp);
        view.setUnappliedAmount(pp.unappliedAmount());

        List<FinSettlement> rows = settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getPrepaymentId, id)
                .orderByDesc(FinSettlement::getSettleDate)
                .orderByDesc(FinSettlement::getCreatedTime));
        Set<Long> payableIds = new HashSet<>();
        BigDecimal applied = BigDecimal.ZERO;
        for (FinSettlement s : rows) {
            payableIds.add(s.getTargetId());
            if (FinSettlement.STATUS_NORMAL.equals(s.getStatus())) {
                applied = applied.add(s.getAmount() == null ? BigDecimal.ZERO : s.getAmount());
            }
        }
        view.setAppliedAmount(applied);
        Map<Long, String> payableDocNos = loadPayableDocNos(payableIds);
        Map<Long, String> voucherDocNos = loadVoucherDocNos(rows);
        List<PrepaymentAppliedLine> lines = new ArrayList<>();
        for (FinSettlement s : rows) {
            PrepaymentAppliedLine l = new PrepaymentAppliedLine();
            l.setSettlementId(s.getId());
            l.setPayableId(s.getTargetId());
            l.setPayableDocNo(payableDocNos.get(s.getTargetId()));
            l.setAmount(s.getAmount());
            l.setSettleDate(s.getSettleDate());
            l.setStatus(s.getStatus());
            l.setReversedDate(s.getReversedDate());
            l.setVoucherDocNo(voucherDocNos.get(s.getId()));
            l.setRemark(s.getRemark());
            lines.add(l);
        }
        view.setApplied(lines);

        List<FinPayable> payables = payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getSupplierId, pp.getSupplierId())
                .ne(FinPayable::getStatus, "SETTLED")
                .orderByAsc(FinPayable::getDueDate)
                .orderByAsc(FinPayable::getCreatedTime)
                .last("LIMIT 50"));
        List<PrepaymentView.PayableOption> options = new ArrayList<>();
        for (FinPayable ap : payables) {
            PrepaymentView.PayableOption o = new PrepaymentView.PayableOption();
            o.setId(ap.getId());
            o.setDocNo(ap.getDocNo());
            o.setBizType(ap.getBizType());
            o.setSourceNo(ap.getBizNo());
            o.setAmount(ap.getAmount());
            BigDecimal settled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
            o.setSettledAmount(settled);
            o.setUnpaidAmount((ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount()).subtract(settled));
            options.add(o);
        }
        view.setPayables(options);

        if (!FinPrepayment.STATUS_OPEN.equals(pp.getStatus()) && pp.isActive()) {
            view.setVoidBlockedReason("已冲抵 " + applied.toPlainString() + " 元，请先作废对应的冲抵记录再作废本单");
        }
        if (!pp.isActive()) {
            view.setVoidBlockedReason("本单已作废");
        }
        return view;
    }

    /** 按供应商汇总未冲抵余额（当前口径：不回答时点问题，D4） */
    public List<PrepaymentBalanceRow> balance() {
        List<PrepaymentBalanceRow> rows = prepaymentMapper.sumBySupplier();
        Set<Long> ids = new HashSet<>();
        for (PrepaymentBalanceRow r : rows) ids.add(r.getSupplierId());
        Map<Long, PartnerRef> refs = loadSuppliers(ids);
        for (PrepaymentBalanceRow r : rows) {
            PartnerRef ref = refs.get(r.getSupplierId());
            if (ref != null) r.setSupplierName(ref.name());
        }
        return rows;
    }

    // ------------------------------------------------------------------ 冲抵

    /**
     * 用预付余额冲抵一张应付。
     * <p>三条硬校验按「冲抵」文案先说清（D6）：同供应商 / 不超预付余额 / 不超应付未结；
     * 通过后交给 {@code ArapService.settleWithPrepayment} 在同一事务里写核销流水 + 凭证 + 回写两边余额。
     */
    @Transactional
    public PrepaymentView apply(Long prepaymentId, PrepaymentApplyRequest req) {
        FinPrepayment pp = require(prepaymentId);
        if (!pp.isActive()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "预付单 " + pp.getDocNo() + " 已作废，不能冲抵");
        }
        if (req.getPayableId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要冲抵的应付单");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "冲抵金额必须大于 0");
        }
        BigDecimal amount = req.getAmount().setScale(4, RoundingMode.HALF_UP);

        FinPayable ap = payableMapper.selectById(req.getPayableId());
        if (ap == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在");
        }
        if (!pp.getSupplierId().equals(ap.getSupplierId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该应付不属于预付单的供应商，不能冲抵（预付只能冲同一供应商的应付）");
        }
        BigDecimal unapplied = pp.unappliedAmount();
        if (amount.compareTo(unapplied) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "冲抵金额超过预付未冲抵余额（剩余 " + unapplied.toPlainString() + "）");
        }
        BigDecimal apTotal = ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount();
        BigDecimal apSettled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
        BigDecimal apUnpaid = apTotal.subtract(apSettled);
        if (amount.compareTo(apUnpaid) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "冲抵金额超过应付未结金额（剩余 " + apUnpaid.toPlainString() + "）");
        }
        if ("SETTLED".equals(ap.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该应付已结清，无需冲抵");
        }

        SettleRequest sr = new SettleRequest();
        sr.setAmount(amount);
        sr.setSettleDate(req.getSettleDate() != null ? req.getSettleDate() : LocalDate.now());
        sr.setMethod(FinPrepayment.METHOD_PREPAY);
        sr.setRemark(StringUtils.hasText(req.getRemark())
                ? req.getRemark() + " / 预付 " + pp.getDocNo()
                : "预付冲抵 " + pp.getDocNo());
        arapService.settleWithPrepayment("PAY", ap.getId(), sr, prepaymentId);
        return detail(prepaymentId);
    }

    // ------------------------------------------------------------------ 作废

    /**
     * 作废预付单（未冲抵时）：出反向凭证（借 1001|1002 / 贷 1123，日期取今天）、状态置 VOID。
     * <p>原凭证不 void：原付款可能落在已关账月份（与 M45 同理由）。
     */
    @Transactional
    public void voidPrepayment(Long id, String remark) {
        FinPrepayment pp = require(id);
        if (!pp.isActive()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该预付单已作废，请勿重复操作");
        }
        long active = settlementMapper.selectCount(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getPrepaymentId, id)
                .eq(FinSettlement::getStatus, FinSettlement.STATUS_NORMAL));
        if (active > 0 || pp.unappliedAmount().compareTo(pp.getAmount()) != 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该预付单已有 " + Math.max(active, 1) + " 笔冲抵，请先作废对应的冲抵记录，再作废本单");
        }

        FinVoucher origin = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, BIZ_TYPE_PREPAYMENT)
                .eq(FinVoucher::getBizId, id)
                .last("LIMIT 1"));
        if (origin == null || !"POSTED".equals(origin.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "原预付凭证已冲销或未记账，无法作废本单");
        }

        String cashSubject = arapService.settleSubject(pp.getMethod());
        String summary = "预付作废 " + pp.getDocNo();
        VoucherPostRequest voucher = new VoucherPostRequest();
        voucher.setBizType(BIZ_TYPE_PREPAYMENT_REVERSAL);
        voucher.setBizId(pp.getId());
        voucher.setBizNo(pp.getDocNo());
        // 红冲日期取今天：原预付日期所在期间可能已关账
        voucher.setVoucherDate(LocalDate.now());
        voucher.setRemark("预付作废 " + pp.getDocNo() + "，红冲原凭证 " + origin.getDocNo()
                + (StringUtils.hasText(remark) ? "；" + remark : ""));
        voucher.setLines(List.of(
                line(summary, cashSubject, pp.getAmount(), null),
                line(summary, SUBJECT_PREPAY, null, pp.getAmount())));
        financeService.post(voucher);

        pp.setStatus(FinPrepayment.STATUS_VOID);
        if (StringUtils.hasText(remark)) {
            pp.setRemark(StringUtils.hasText(pp.getRemark()) ? pp.getRemark() + " / " + remark : remark);
        }
        requireUpdated(prepaymentMapper.updateById(pp), "预付单");
    }

    // ------------------------------------------------------------------ 内部

    /** 供应商存在性：SPI 查不到就是不存在/已停用（与账龄表同一判据） */
    private boolean supplierExists(Long supplierId) {
        return loadSuppliers(Set.of(supplierId)).containsKey(supplierId);
    }

    private Map<Long, PartnerRef> loadSuppliers(Set<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        PartnerDirectory dir = directoryProvider.orderedStream().findFirst().orElse(null);
        if (dir == null) {
            // 没有供应商目录组件时不阻断记账（登记预付不依赖名称），只是名称显示为空
            return Map.of();
        }
        return dir.load(PartnerDirectory.TYPE_SUPPLIER, ids);
    }

    private void fillSupplierNames(List<FinPrepayment> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Set<Long> ids = new HashSet<>();
        for (FinPrepayment pp : rows) {
            if (pp.getSupplierId() != null) ids.add(pp.getSupplierId());
        }
        Map<Long, PartnerRef> refs = loadSuppliers(ids);
        for (FinPrepayment pp : rows) {
            PartnerRef ref = refs.get(pp.getSupplierId());
            if (ref != null) pp.setSupplierName(ref.name());
        }
    }

    private FinPrepayment require(Long id) {
        FinPrepayment pp = prepaymentMapper.selectById(id);
        if (pp == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "预付单不存在");
        }
        return pp;
    }

    /**
     * 单号 YFK + yyyyMMdd + 4 位序号。
     * <p>取 max **必须含已逻辑删除的行**（坑 17）：删掉当天最后一张后 max 会回退，直接撞唯一索引。
     */
    private String nextDocNo(LocalDate date) {
        String prefix = "YFK" + date.format(DOC_DATE_FMT);
        String max = prepaymentMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (StringUtils.hasText(max) && max.length() > prefix.length()) {
            seq = Integer.parseInt(max.substring(prefix.length())) + 1;
        }
        return prefix + String.format("%04d", seq);
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subjectCode);
        l.setDebitAmount(debit);
        l.setCreditAmount(credit);
        return l;
    }

    private Map<Long, String> loadPayableDocNos(Set<Long> ids) {
        Map<Long, String> map = new HashMap<>();
        if (ids.isEmpty()) {
            return map;
        }
        for (FinPayable ap : payableMapper.selectBatchIds(ids)) {
            map.put(ap.getId(), ap.getDocNo());
        }
        return map;
    }

    /** 冲抵流水的凭证号（bizType=PAYMENT、bizId=核销单 id），批量取 */
    private Map<Long, String> loadVoucherDocNos(List<FinSettlement> rows) {
        Map<Long, String> map = new HashMap<>();
        if (rows.isEmpty()) {
            return map;
        }
        Set<Long> ids = new HashSet<>();
        for (FinSettlement s : rows) ids.add(s.getId());
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, ArapService.BIZ_TYPE_PAYMENT)
                .in(FinVoucher::getBizId, ids))) {
            map.put(v.getBizId(), v.getDocNo());
        }
        return map;
    }

    /** 乐观锁：updateById 更新 0 行不抛异常（坑 52） */
    private void requireUpdated(int rows, String label) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, label + "已被他人修改，请刷新重试");
        }
    }
}
