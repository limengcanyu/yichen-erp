package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinInvoiceMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 发票管理：销项关联应收、进项关联应付；支持部分开票、作废释放额度。
 * 仅做业务登记，不对接税局，也不重复生成已由出入库审核完成的记账凭证。
 */
@Service
@RequiredArgsConstructor
public class InvoiceService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final FinInvoiceMapper invoiceMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;

    @Transactional
    public FinInvoice create(InvoiceCreateRequest req) {
        String type = normalizeType(req.getInvoiceType());
        if (req.getTargetId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择关联应收单或应付单");
        }
        BigDecimal amount = positiveAmount(req.getAmount());
        TargetInfo target = loadTarget(type, req.getTargetId());
        ensureWithinLimit(target, amount);

        FinInvoice invoice = new FinInvoice();
        invoice.setInvoiceType(type);
        invoice.setTargetId(target.id());
        invoice.setSourceNo(target.bizNo());
        invoice.setPartnerId(target.partnerId());
        invoice.setAmount(amount);
        invoice.setStatus("DRAFT");
        invoice.setRemark(req.getRemark());
        invoice.setDocNo(nextDocNo("OUTPUT".equals(type) ? "XF" : "JX"));
        invoiceMapper.insert(invoice);
        return invoice;
    }

    /** 开票：税局号码必填、类型内唯一，并再次校验累计开票额度 */
    @Transactional
    public FinInvoice issue(Long id, InvoiceIssueRequest req) {
        FinInvoice invoice = requireInvoice(id);
        if (!"DRAFT".equals(invoice.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的发票可以开票");
        }
        if (!StringUtils.hasText(req.getInvoiceNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票号码不能为空");
        }
        String invoiceNo = req.getInvoiceNo().trim();
        Long duplicate = invoiceMapper.selectCount(new LambdaQueryWrapper<FinInvoice>()
                .eq(FinInvoice::getInvoiceType, invoice.getInvoiceType())
                .eq(FinInvoice::getInvoiceNo, invoiceNo));
        if (duplicate > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该发票号码已登记，不能重复开票");
        }

        TargetInfo target = loadTarget(invoice.getInvoiceType(), invoice.getTargetId());
        ensureWithinLimit(target, invoice.getAmount());
        BigDecimal newInvoiced = target.invoicedAmount().add(invoice.getAmount());
        updateTargetInvoiced(invoice.getInvoiceType(), target, newInvoiced);

        invoice.setInvoiceNo(invoiceNo);
        invoice.setInvoiceTitle(req.getInvoiceTitle());
        invoice.setTaxNo(req.getTaxNo());
        invoice.setInvoiceDate(req.getInvoiceDate() != null ? req.getInvoiceDate() : LocalDate.now());
        invoice.setIssuedTime(LocalDateTime.now());
        invoice.setStatus("ISSUED");
        invoiceMapper.updateById(invoice);
        return invoice;
    }

    /** 作废：仅已开票发票可作废，同时释放关联往来单的开票额度 */
    @Transactional
    public FinInvoice voidInvoice(Long id) {
        FinInvoice invoice = requireInvoice(id);
        if (!"ISSUED".equals(invoice.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已开票发票可以作废");
        }
        TargetInfo target = loadTarget(invoice.getInvoiceType(), invoice.getTargetId());
        BigDecimal newInvoiced = target.invoicedAmount().subtract(invoice.getAmount());
        if (newInvoiced.signum() < 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "关联往来单已开票金额异常，不能作废");
        }
        updateTargetInvoiced(invoice.getInvoiceType(), target, newInvoiced);
        invoice.setStatus("VOID");
        invoice.setVoidTime(LocalDateTime.now());
        invoiceMapper.updateById(invoice);
        return invoice;
    }

    public IPage<FinInvoice> page(long pageNum, long pageSize, String invoiceType,
                                  String status, String keyword, Long targetId) {
        LambdaQueryWrapper<FinInvoice> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(invoiceType)) wrapper.eq(FinInvoice::getInvoiceType, normalizeType(invoiceType));
        if (StringUtils.hasText(status)) wrapper.eq(FinInvoice::getStatus, status);
        if (targetId != null) wrapper.eq(FinInvoice::getTargetId, targetId);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinInvoice::getDocNo, keyword)
                    .or().like(FinInvoice::getInvoiceNo, keyword));
        }
        wrapper.orderByDesc(FinInvoice::getCreatedTime);
        return invoiceMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public FinInvoice detail(Long id) {
        return requireInvoice(id);
    }

    private FinInvoice requireInvoice(Long id) {
        FinInvoice invoice = invoiceMapper.selectById(id);
        if (invoice == null) throw new BusinessException(ErrorCode.NOT_FOUND, "发票记录不存在");
        return invoice;
    }

    private TargetInfo loadTarget(String type, Long id) {
        if ("OUTPUT".equals(type)) {
            FinReceivable ar = receivableMapper.selectById(id);
            if (ar == null) throw new BusinessException(ErrorCode.NOT_FOUND, "关联应收单不存在");
            return new TargetInfo(ar.getId(), ar.getCustomerId(), zeroIfNull(ar.getAmount()),
                    zeroIfNull(ar.getInvoicedAmount()), ar.getVersion(), ar.getBizNo());
        }
        FinPayable ap = payableMapper.selectById(id);
        if (ap == null) throw new BusinessException(ErrorCode.NOT_FOUND, "关联应付单不存在");
        return new TargetInfo(ap.getId(), ap.getSupplierId(), zeroIfNull(ap.getAmount()),
                zeroIfNull(ap.getInvoicedAmount()), ap.getVersion(), ap.getBizNo());
    }

    private void ensureWithinLimit(TargetInfo target, BigDecimal amount) {
        BigDecimal remaining = target.totalAmount().subtract(target.invoicedAmount());
        if (amount.compareTo(remaining) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "开票金额超过可开票额度（剩余 " + remaining.toPlainString() + "）");
        }
    }

    /** 通过往来单 version 乐观锁防止并发开票突破额度 */
    private void updateTargetInvoiced(String type, TargetInfo target, BigDecimal newAmount) {
        int updated;
        if ("OUTPUT".equals(type)) {
            FinReceivable ar = new FinReceivable();
            ar.setId(target.id());
            ar.setVersion(target.version());
            ar.setInvoicedAmount(newAmount.setScale(4, RoundingMode.HALF_UP));
            updated = receivableMapper.updateById(ar);
        } else {
            FinPayable ap = new FinPayable();
            ap.setId(target.id());
            ap.setVersion(target.version());
            ap.setInvoicedAmount(newAmount.setScale(4, RoundingMode.HALF_UP));
            updated = payableMapper.updateById(ap);
        }
        if (updated == 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "往来单已被其他操作修改，请刷新后重试");
        }
    }

    private String normalizeType(String type) {
        if (!"OUTPUT".equalsIgnoreCase(type) && !"INPUT".equalsIgnoreCase(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票类型只能是 OUTPUT 或 INPUT");
        }
        return type.toUpperCase();
    }

    private BigDecimal positiveAmount(BigDecimal value) {
        if (value == null || value.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票金额必须大于 0");
        }
        return value.setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String nextDocNo(String prefix) {
        String p = prefix + LocalDate.now().format(DOC_DATE_FMT) + "-";
        FinInvoice max = invoiceMapper.selectOne(new LambdaQueryWrapper<FinInvoice>()
                .likeRight(FinInvoice::getDocNo, p)
                .orderByDesc(FinInvoice::getDocNo)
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

    private record TargetInfo(Long id, Long partnerId, BigDecimal totalAmount,
                              BigDecimal invoicedAmount, Integer version, String bizNo) {
    }
}
