package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PurchaseOrderTrace;
import com.yichen.common.spi.PurchaseReceiveTrace;
import com.yichen.common.spi.ReceiveLine;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.dto.InvoiceItemRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinInvoiceItem;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinInvoiceItemMapper;
import com.yichen.finance.mapper.FinInvoiceMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 发票管理：销项关联应收、进项关联应付；支持部分开票、作废释放额度。
 * 仅做业务登记，不对接税局，也不重复生成已由出入库审核完成的记账凭证。
 */
@Service
@RequiredArgsConstructor
public class InvoiceService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final FinInvoiceMapper invoiceMapper;
    private final FinInvoiceItemMapper invoiceItemMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    /** purchase 模块提供的「入库单 ↔ 采购订单」查询；单模块场景可能不存在 */
    private final ObjectProvider<PurchaseOrderTrace> traceProvider;
    /** purchase 模块提供的「入库行 + 已开票数量」读写；缺失时退化为只能按总额开票 */
    private final ObjectProvider<PurchaseReceiveTrace> receiveTraceProvider;

    @Transactional
    public FinInvoice create(InvoiceCreateRequest req) {
        String type = normalizeType(req.getInvoiceType());
        if (req.getTargetId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择关联应收单或应付单");
        }
        List<InvoiceItemRequest> itemReqs = req.getItems() == null ? List.of() : req.getItems().stream()
                .filter(it -> it != null && it.getReceiveItemId() != null)
                .toList();
        TargetInfo target = loadTarget(type, req.getTargetId());
        if (!itemReqs.isEmpty()) {
            return createWithItems(type, target, itemReqs, req);
        }
        BigDecimal amount = positiveAmount(req.getAmount());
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

    /**
     * 按入库行开票（M12-K-B）：每行对应一条入库单行，数量不得超过该行未开票数量。
     * 头金额由行汇总，仍受「应付剩余可开票额」约束。
     */
    private FinInvoice createWithItems(String type, TargetInfo target,
                                       List<InvoiceItemRequest> itemReqs, InvoiceCreateRequest req) {
        if (!"INPUT".equals(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "只有进项发票可以按入库行开票");
        }
        PurchaseReceiveTrace trace = receiveTraceProvider.getIfAvailable();
        if (trace == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "行级开票不可用：采购模块未启用");
        }
        if (!"PURCHASE_RECEIVE".equals(target.bizType()) || target.bizId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该应付单不是采购入库产生，不能按入库行开票");
        }
        Map<Long, ReceiveLine> lineMap = new HashMap<>();
        for (ReceiveLine line : trace.receiveLines(target.bizId())) {
            lineMap.put(line.receiveItemId(), line);
        }

        List<FinInvoiceItem> items = new ArrayList<>(itemReqs.size());
        BigDecimal total = BigDecimal.ZERO;
        int lineNo = 1;
        for (InvoiceItemRequest itemReq : itemReqs) {
            ReceiveLine line = lineMap.get(itemReq.getReceiveItemId());
            if (line == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "入库行不存在或不属于该应付单：" + itemReq.getReceiveItemId());
            }
            BigDecimal qty = itemReq.getQuantity();
            if (qty == null || qty.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "开票数量必须大于 0");
            }
            BigDecimal qty4 = qty.setScale(4, RoundingMode.HALF_UP);
            if (qty4.compareTo(line.openQty()) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "开票数量超过入库行剩余可开票数量（剩余 " + line.openQty().toPlainString() + "）");
            }
            BigDecimal price = itemReq.getPrice() != null
                    ? itemReq.getPrice().setScale(4, RoundingMode.HALF_UP)
                    : zeroIfNull(line.price()).setScale(4, RoundingMode.HALF_UP);
            if (price.signum() < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "开票单价不能为负数");
            }
            BigDecimal amount = qty4.multiply(price).setScale(4, RoundingMode.HALF_UP);

            FinInvoiceItem item = new FinInvoiceItem();
            item.setLineNo(lineNo++);
            item.setReceiveItemId(line.receiveItemId());
            item.setOrderItemId(line.orderItemId());
            item.setMaterialId(line.materialId());
            item.setQuantity(qty4);
            item.setPrice(price);
            item.setAmount(amount);
            item.setStatus("NORMAL");
            items.add(item);
            total = total.add(amount);
        }

        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票金额必须大于 0");
        }
        if (req.getAmount() != null && req.getAmount().subtract(total).abs().compareTo(new BigDecimal("0.01")) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "发票总额与明细行合计不一致（明细合计 " + total.toPlainString() + "）");
        }
        ensureWithinLimit(target, total);

        FinInvoice invoice = new FinInvoice();
        invoice.setInvoiceType(type);
        invoice.setTargetId(target.id());
        invoice.setSourceNo(target.bizNo());
        invoice.setPartnerId(target.partnerId());
        invoice.setAmount(total);
        invoice.setStatus("DRAFT");
        invoice.setRemark(req.getRemark());
        invoice.setDocNo(nextDocNo("JX"));
        invoiceMapper.insert(invoice);
        for (FinInvoiceItem item : items) {
            item.setInvoiceId(invoice.getId());
            invoiceItemMapper.insert(item);
        }
        invoice.setItems(items);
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
        // 行级累加：条件更新兜住并发，任何一行超开都回滚整张发票
        applyInvoicedQty(invoice.getId(), false);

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
        applyInvoicedQty(invoice.getId(), true);
        invoice.setStatus("VOID");
        invoice.setVoidTime(LocalDateTime.now());
        invoiceMapper.updateById(invoice);
        return invoice;
    }

    public IPage<FinInvoice> page(long pageNum, long pageSize, String invoiceType,
                                  String status, String keyword, Long targetId) {
        return page(pageNum, pageSize, invoiceType, status, keyword, targetId, null);
    }

    /**
     * 列表（M12-K-A 加「来源采购订单」两跳筛选）。
     * purchaseOrderNo 只对进项发票有意义：发票 → 应付 → 入库单 → 采购订单。
     */
    public IPage<FinInvoice> page(long pageNum, long pageSize, String invoiceType,
                                  String status, String keyword, Long targetId, String purchaseOrderNo) {
        LambdaQueryWrapper<FinInvoice> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(invoiceType)) wrapper.eq(FinInvoice::getInvoiceType, normalizeType(invoiceType));
        if (StringUtils.hasText(status)) wrapper.eq(FinInvoice::getStatus, status);
        if (targetId != null) wrapper.eq(FinInvoice::getTargetId, targetId);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinInvoice::getDocNo, keyword)
                    .or().like(FinInvoice::getInvoiceNo, keyword));
        }
        if (StringUtils.hasText(purchaseOrderNo)) {
            if (invoiceType != null && !"INPUT".equalsIgnoreCase(invoiceType)) {
                // 销项没有采购订单，按采购订单筛必然是空集
                return new Page<>(pageNum, pageSize);
            }
            PurchaseOrderTrace trace = traceProvider.getIfAvailable();
            if (trace == null) {
                return new Page<>(pageNum, pageSize);
            }
            Set<Long> receiveIds = trace.receiveIdsByOrderNo(purchaseOrderNo);
            if (receiveIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            List<Long> payableIds = payableIdsByReceiveIds(receiveIds);
            if (payableIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            wrapper.eq(FinInvoice::getInvoiceType, "INPUT").in(FinInvoice::getTargetId, payableIds);
        }
        wrapper.orderByDesc(FinInvoice::getCreatedTime);
        IPage<FinInvoice> page = invoiceMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillPurchaseOrderNo(page.getRecords());
        return page;
    }

    /** 列表展示字段：进项发票回填来源采购订单号（两次批量查询，不做 N+1） */
    private void fillPurchaseOrderNo(List<FinInvoice> invoices) {
        PurchaseOrderTrace trace = traceProvider.getIfAvailable();
        if (trace == null || invoices.isEmpty()) {
            return;
        }
        Set<Long> payableIds = invoices.stream()
                .filter(inv -> "INPUT".equals(inv.getInvoiceType()) && inv.getTargetId() != null)
                .map(FinInvoice::getTargetId)
                .collect(Collectors.toSet());
        if (payableIds.isEmpty()) {
            return;
        }
        Map<Long, Long> receiveIdByPayable = payableMapper.selectBatchIds(payableIds).stream()
                .filter(ap -> "PURCHASE_RECEIVE".equals(ap.getBizType()) && ap.getBizId() != null)
                .collect(Collectors.toMap(FinPayable::getId, FinPayable::getBizId));
        Map<Long, String> orderNoByReceive = trace.orderNoByReceiveIds(receiveIdByPayable.values());
        for (FinInvoice invoice : invoices) {
            Long receiveId = receiveIdByPayable.get(invoice.getTargetId());
            if (receiveId != null) {
                invoice.setPurchaseOrderNo(orderNoByReceive.get(receiveId));
            }
        }
    }

    /** 入库单 id 集合 → 对应应付单 id（PURCHASE_RECEIVE） */
    private List<Long> payableIdsByReceiveIds(Collection<Long> receiveIds) {
        return payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                        .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                        .in(FinPayable::getBizId, receiveIds))
                .stream().map(FinPayable::getId).toList();
    }

    public FinInvoice detail(Long id) {
        FinInvoice invoice = requireInvoice(id);
        invoice.setItems(listItems(id));
        return invoice;
    }

    /** 发票明细行（按行号） */
    public List<FinInvoiceItem> listItems(Long invoiceId) {
        return invoiceItemMapper.selectList(new LambdaQueryWrapper<FinInvoiceItem>()
                .eq(FinInvoiceItem::getInvoiceId, invoiceId)
                .orderByAsc(FinInvoiceItem::getLineNo));
    }

    /**
     * 按入库行开票的候选行：该应付单对应入库单里还有未开票数量的行（M12-K-B）。
     */
    public List<ReceiveLine> openReceiveLines(Long payableId) {
        FinPayable payable = payableMapper.selectById(payableId);
        if (payable == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "关联应付单不存在");
        }
        if (!"PURCHASE_RECEIVE".equals(payable.getBizType()) || payable.getBizId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该应付单不是采购入库产生，没有入库行可开票");
        }
        PurchaseReceiveTrace trace = receiveTraceProvider.getIfAvailable();
        if (trace == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "行级开票不可用：采购模块未启用");
        }
        return trace.receiveLines(payable.getBizId()).stream()
                .filter(line -> line.openQty().signum() > 0)
                .toList();
    }

    /** 发票行 → 入库行已开票数量累加（reverse=true 回退） */
    private void applyInvoicedQty(Long invoiceId, boolean reverse) {
        List<FinInvoiceItem> items = listItems(invoiceId);
        if (items.isEmpty()) {
            return;
        }
        Map<Long, BigDecimal> delta = new LinkedHashMap<>();
        for (FinInvoiceItem item : items) {
            if (item.getReceiveItemId() == null || item.getQuantity() == null) {
                continue;
            }
            BigDecimal qty = reverse ? item.getQuantity().negate() : item.getQuantity();
            delta.merge(item.getReceiveItemId(), qty, BigDecimal::add);
        }
        if (delta.isEmpty()) {
            return;
        }
        PurchaseReceiveTrace trace = receiveTraceProvider.getIfAvailable();
        if (trace == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    reverse ? "行级开票不可用，无法回退已开票数量" : "行级开票不可用：采购模块未启用");
        }
        int updated = trace.incrementInvoicedQty(delta);
        if (updated < delta.size()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    reverse ? "入库行已开票数量异常，无法回退，请联系管理员核对" 
                            : "入库行已开票数量超出本次入库数量，请刷新后重试");
        }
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
                    zeroIfNull(ar.getInvoicedAmount()), ar.getVersion(), ar.getBizNo(),
                    ar.getBizType(), ar.getBizId());
        }
        FinPayable ap = payableMapper.selectById(id);
        if (ap == null) throw new BusinessException(ErrorCode.NOT_FOUND, "关联应付单不存在");
        return new TargetInfo(ap.getId(), ap.getSupplierId(), zeroIfNull(ap.getAmount()),
                zeroIfNull(ap.getInvoicedAmount()), ap.getVersion(), ap.getBizNo(),
                ap.getBizType(), ap.getBizId());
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
                              BigDecimal invoicedAmount, Integer version, String bizNo,
                              String bizType, Long bizId) {
    }
}
