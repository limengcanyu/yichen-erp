package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.ProfitReportRow;
import com.yichen.finance.dto.SettleRequest;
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
import java.util.List;
import java.util.stream.Collectors;

/**
 * 应收应付服务：业务审核时自动生成往来、部分/全额核销、经营利润报表
 */
@Service
@RequiredArgsConstructor
public class ArapService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinSettlementMapper settlementMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper voucherLineMapper;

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
        ap.setStatus("OPEN");
        ap.setRemark(req.getRemark());
        ap.setDocNo(nextDocNo("YF", payableMapper.selectList(null)));
        payableMapper.insert(ap);
        return ap;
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
     * 核销：支持部分/全额，超额抛 10001；每次核销写流水
     */
    @Transactional
    public void settle(String type, Long id, SettleRequest req) {
        if (!"RECEIVE".equalsIgnoreCase(type) && !"PAY".equalsIgnoreCase(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "核销类型只能是 RECEIVE 或 PAY");
        }
        if (req.getAmount() == null || req.getAmount().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "核销金额必须大于 0");
        }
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
    }

    public List<FinSettlement> settlements(String settleType, Long targetId) {
        LambdaQueryWrapper<FinSettlement> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(settleType)) wrapper.eq(FinSettlement::getSettleType, settleType.toUpperCase());
        if (targetId != null) wrapper.eq(FinSettlement::getTargetId, targetId);
        wrapper.orderByDesc(FinSettlement::getCreatedTime);
        return settlementMapper.selectList(wrapper);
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
