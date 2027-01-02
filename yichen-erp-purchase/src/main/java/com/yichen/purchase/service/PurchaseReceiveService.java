package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.dto.BatchInfo;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReceiveResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import com.yichen.purchase.support.PaymentTerms;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 采购入库单服务：从审核通过的采购订单生成，审核时增加库存并回写已收数量
 */
@Service
@RequiredArgsConstructor
public class PurchaseReceiveService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final PurchaseReceiveMapper receiveMapper;
    private final PurchaseReceiveItemMapper receiveItemMapper;
    private final PurchaseOrderMapper orderMapper;
    private final PurchaseOrderItemMapper orderItemMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final PaymentTerms paymentTerms;
    private final InventoryService inventoryService;
    private final FinanceService financeService;
    private final ArapService arapService;
    private final ApprovalEngine approvalEngine;

    private static final String BIZ = ApprovalBizType.PURCHASE_RECEIVE;

    public IPage<PurchaseReceive> page(long pageNum, long pageSize, String keyword, String status) {
        return page(pageNum, pageSize, keyword, status, null);
    }

    /**
     * 列表：可按来源采购订单号筛（两跳：先模糊查订单拿 id，再 in 到入库单）。
     * 订单号查不到时直接返回空页——不能退化成「不筛」，否则用户以为筛了其实全量。
     */
    public IPage<PurchaseReceive> page(long pageNum, long pageSize, String keyword, String status,
                                       String orderNo) {
        LambdaQueryWrapper<PurchaseReceive> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(PurchaseReceive::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseReceive::getStatus, status);
        }
        if (StringUtils.hasText(orderNo)) {
            List<Long> orderIds = orderMapper.selectList(new LambdaQueryWrapper<PurchaseOrder>()
                            .select(PurchaseOrder::getId)
                            .like(PurchaseOrder::getDocNo, orderNo))
                    .stream().map(PurchaseOrder::getId).toList();
            if (orderIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            wrapper.in(PurchaseReceive::getOrderId, orderIds);
        }
        wrapper.orderByDesc(PurchaseReceive::getCreatedTime);
        IPage<PurchaseReceive> page = receiveMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillOrderNo(page.getRecords());
        return page;
    }

    /** 一次 in 查回订单号，避免按行 N+1 */
    private void fillOrderNo(List<PurchaseReceive> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> orderIds = records.stream().map(PurchaseReceive::getOrderId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (orderIds.isEmpty()) {
            return;
        }
        java.util.Map<Long, String> noById = orderMapper.selectBatchIds(orderIds).stream()
                .collect(java.util.stream.Collectors.toMap(PurchaseOrder::getId, PurchaseOrder::getDocNo,
                        (a, b) -> a));
        records.forEach(r -> r.setOrderNo(noById.get(r.getOrderId())));
    }

    public ReceiveResponse detail(Long id) {
        PurchaseReceive receive = receiveMapper.selectById(id);
        if (receive == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "入库单不存在");
        }
        List<PurchaseReceiveItem> items = receiveItemMapper.selectList(
                new LambdaQueryWrapper<PurchaseReceiveItem>().eq(PurchaseReceiveItem::getReceiveId, id)
                        .orderByAsc(PurchaseReceiveItem::getId));
        fillOrderNo(List.of(receive));
        return ReceiveResponse.of(receive, items);
    }

    /**
     * 从采购订单生成入库单（草稿）：只允许 APPROVED 订单，校验未超收
     */
    @Transactional
    public PurchaseReceive create(ReceiveRequest req) {
        if (req.getOrderId() == null || req.getWarehouseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "采购订单和仓库不能为空");
        }
        PurchaseOrder order = orderMapper.selectById(req.getOrderId());
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "采购订单不存在");
        }
        if (!"APPROVED".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已审核的采购订单才能生成入库单");
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(req.getWarehouseId());
        if (warehouse == null || !"ENABLED".equals(warehouse.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在或已停用");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库明细不能为空");
        }

        PurchaseReceive receive = new PurchaseReceive();
        receive.setOrderId(order.getId());
        receive.setSupplierId(order.getSupplierId());
        receive.setWarehouseId(req.getWarehouseId());
        receive.setReceiveDate(req.getReceiveDate() != null ? req.getReceiveDate() : LocalDate.now());
        receive.setRemark(req.getRemark());
        receive.setStatus("DRAFT");
        receive.setDocNo(generateDocNo());
        receiveMapper.insert(receive);

        BigDecimal totalQty = BigDecimal.ZERO;
        for (ReceiveRequest.Item reqItem : req.getItems()) {
            if (reqItem.getOrderItemId() == null || reqItem.getQuantity() == null
                    || reqItem.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "入库明细的订单行和数量必须有效");
            }
            PurchaseOrderItem orderItem = orderItemMapper.selectById(reqItem.getOrderItemId());
            if (orderItem == null || !orderItem.getOrderId().equals(order.getId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "订单行不属于该采购订单");
            }
            BigDecimal ordered = orderItem.getQuantity();
            BigDecimal received = orderItem.getReceivedQty() == null ? BigDecimal.ZERO : orderItem.getReceivedQty();
            if (ordered.subtract(received).compareTo(reqItem.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "入库数量超过订单行未收数量（可收 " + ordered.subtract(received).toPlainString() + "）");
            }

            PurchaseReceiveItem item = new PurchaseReceiveItem();
            item.setReceiveId(receive.getId());
            item.setOrderItemId(orderItem.getId());
            item.setMaterialId(orderItem.getMaterialId());
            item.setQuantity(reqItem.getQuantity());
            item.setPrice(orderItem.getPrice());
            BigDecimal entryAmount = reqItem.getQuantity().multiply(orderItem.getPrice());
            // 价税分离（M144）：税率<b>继承订单行快照</b>（订单行又来自下单时的物料默认值），
            // 不重取物料当前税率——物料事后调税率不该让已入库的进项税漂移（设计 R5/判据 9）。
            // 金额口径同样继承订单行（M146）：价外时 price 是净价，合计由 净额 + 税额 得出
            BigDecimal rate = com.yichen.common.util.TaxSplit.rateOf(orderItem.getTaxRate());
            String mode = com.yichen.common.util.TaxMode.normalize(orderItem.getTaxMode());
            boolean exclusive = com.yichen.common.util.TaxMode.isExclusive(mode);
            com.yichen.common.util.TaxSplit.Split taxSplit = exclusive
                    ? com.yichen.common.util.TaxSplit.ofExclusive(entryAmount, rate)
                    : com.yichen.common.util.TaxSplit.of(entryAmount, rate);
            item.setAmount(exclusive ? taxSplit.net().add(taxSplit.tax()) : entryAmount);
            item.setTaxRate(rate);
            item.setTaxMode(mode);
            item.setNetAmount(taxSplit.net());
            item.setTaxAmount(taxSplit.tax());
            // 批次空值存 null（不归一成 DEFAULT）：null 表示「未指定批次」，明细才看得出这是默认桶入库
            item.setBatchNo(StringUtils.hasText(reqItem.getBatchNo())
                    ? InventoryService.normalizeBatch(reqItem.getBatchNo()) : null);
            item.setSerialNos(reqItem.getSerialNos());
            item.setSupplierBatchNo(reqItem.getSupplierBatchNo());
            item.setProductionDate(reqItem.getProductionDate());
            item.setExpiryDate(reqItem.getExpiryDate());
            item.setRemark(reqItem.getRemark());
            item.setRowStatus("NORMAL");
            receiveItemMapper.insert(item);
            totalQty = totalQty.add(item.getQuantity());
        }
        receive.setTotalQty(totalQty);
        receiveMapper.updateById(receive);
        return receive;
    }

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     *
     * <p>入库单原本只有 DRAFT→APPROVED 一跳，接审批后多一个 SUBMITTED 中间态——
     * 只有配了规则才会出现，没配规则时仍是点一次就过账（既有链路与测试不受影响）。</p>
     */
    @Transactional
    public void approve(Long id) {
        PurchaseReceive receive = requireReceive(id);
        if ("SUBMITTED".equals(receive.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!"DRAFT".equals(receive.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的入库单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, receive.getDocNo(), totalAmount(id),
                ApprovalBizType.SOURCE_MANUAL)) {
            markApproved(id);
            return;
        }
        receive.setStatus("SUBMITTED");
        receiveMapper.updateById(receive);
    }

    /** 驳回：审批链终止后入库单转 REJECTED，可删除后重开 */
    /**
     * 驳回：有在途流程就走审批驳回（意见必填、流程终止）；没有流程（该单据未配规则）
     * 则直接打回 REJECTED，与接入审批前一致。
     */
    @Transactional
    public void reject(Long id, String comment) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.reject(BIZ, id, comment);
        } else {
            markRejected(id, comment);
        }
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        PurchaseReceive receive = requireReceive(id);
        if (!"SUBMITTED".equals(receive.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的入库单才能驳回");
        }
        receive.setStatus("REJECTED");
        receive.setAuditorId(currentUserId());
        receive.setAuditTime(LocalDateTime.now());
        receiveMapper.updateById(receive);
    }

    /**
     * 过账入库：DRAFT/SUBMITTED -> APPROVED，增加库存、写流水、回写订单行已收数量
     */
    @Transactional
    public void markApproved(Long id) {
        PurchaseReceive receive = requireReceive(id);
        if (!"DRAFT".equals(receive.getStatus()) && !"SUBMITTED".equals(receive.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的入库单才能审核");
        }
        List<PurchaseReceiveItem> items = receiveItemMapper.selectList(
                new LambdaQueryWrapper<PurchaseReceiveItem>().eq(PurchaseReceiveItem::getReceiveId, id));
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库单没有明细");
        }

        for (PurchaseReceiveItem item : items) {
            // 审核时再次校验超收（多张草稿同时排队时，先审先得，防止累计超收）
            PurchaseOrderItem orderItem = orderItemMapper.selectById(item.getOrderItemId());
            if (orderItem == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "来源订单行不存在");
            }
            BigDecimal ordered = orderItem.getQuantity();
            BigDecimal received = orderItem.getReceivedQty() == null ? BigDecimal.ZERO : orderItem.getReceivedQty();
            if (ordered.subtract(received).compareTo(item.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "入库数量超过订单行未收数量（可收 " + ordered.subtract(received).toPlainString() + "）");
            }
            // 增加库存（内部事务嵌套，共用外层事务）；带批次属性走 BatchInfo 重载，顺带建档（M16-C）
            // 生产日期 / 失效日期 / 供应商批号落在档案上，FEFO 与过期守卫才有数据可用
            // 序列号物料（M65）：行内 serial_nos 逐件入库，返回实际桶名（序列号串）写回行
            // 入库成本用**不含税单价**（M144）：进项税是可抵扣的，把税记进存货会让 1405 与总账凭证（借 1405 净额）
            // 差一整个税点，存货估值对不上（判据 8 容差 0.01）。历史行 net 为 NULL → 兜底等于含税单价，与 M144 前一致。
            String bucket = inventoryService.increaseForLine(item.getMaterialId(), receive.getWarehouseId(),
                    BatchInfo.of(item.getBatchNo(), item.getSupplierBatchNo(),
                            item.getProductionDate(), item.getExpiryDate()),
                    item.getSerialNos(), item.getQuantity(), netUnitPrice(item),
                    "PUR_IN", "PURCHASE_RECEIVE", receive.getId(), receive.getDocNo(),
                    null, null);
            if (item.getSerialNos() != null && !item.getSerialNos().isBlank()) {
                item.setBatchNo(bucket);
                receiveItemMapper.updateById(item);
            }
            // 回写采购订单行已收数量
            BigDecimal newReceived = received.add(item.getQuantity());
            orderItem.setReceivedQty(newReceived);
            orderItemMapper.updateById(orderItem);
        }

        receive.setStatus("APPROVED");
        receive.setAuditorId(currentUserId());
        receive.setAuditTime(LocalDateTime.now());
        receiveMapper.updateById(receive);

        // 自动记账（M144 价税分离）：借 库存商品(1405) 净额 / 借 应交税费-进项税额(2221-01) 税额 /
        // 贷 应付账款(2202) 含税合计。税率为 0（未维护）时只有两行，与 M144 之前完全一致。
        VoucherPostRequest voucherReq = new VoucherPostRequest();
        voucherReq.setBizType("PURCHASE_RECEIVE");
        voucherReq.setBizId(receive.getId());
        voucherReq.setBizNo(receive.getDocNo());
        voucherReq.setVoucherDate(receive.getReceiveDate());
        voucherReq.setRemark("采购入库自动记账：" + receive.getDocNo());
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        BigDecimal payableAmount = BigDecimal.ZERO;
        BigDecimal netTotal = BigDecimal.ZERO;
        BigDecimal taxTotal = BigDecimal.ZERO;
        for (PurchaseReceiveItem item : items) {
            BigDecimal amount = item.getAmount() == null ? BigDecimal.ZERO : item.getAmount();
            if (amount.signum() == 0) continue;
            payableAmount = payableAmount.add(amount);
            // 历史行 net/tax 为 NULL 时按「税 0、净额 = 合计」兜底，等价于 M144 之前的两行凭证
            com.yichen.common.util.TaxSplit.Split split =
                    com.yichen.common.util.TaxSplit.ofRow(amount, item.getNetAmount(), item.getTaxAmount());
            netTotal = netTotal.add(split.net());
            taxTotal = taxTotal.add(split.tax());
            // 坑 35：金额为 0 的分录会被 FinanceService.post 拒掉，必须逐行判断再 add
            if (split.net().signum() > 0) {
                VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
                debit.setSubjectCode("1405");
                debit.setSummary("采购入库-" + receive.getDocNo());
                debit.setDebitAmount(split.net());
                lines.add(debit);
            }
            if (split.hasTax()) {
                VoucherPostRequest.Line taxLine = new VoucherPostRequest.Line();
                taxLine.setSubjectCode("2221-01");
                taxLine.setSummary("采购进项税-" + receive.getDocNo());
                taxLine.setDebitAmount(split.tax());
                lines.add(taxLine);
            }

            VoucherPostRequest.Line credit = new VoucherPostRequest.Line();
            credit.setSubjectCode("2202");
            credit.setSummary("采购入库-" + receive.getDocNo());
            credit.setCreditAmount(amount);
            lines.add(credit);
        }
        if (!lines.isEmpty()) {
            voucherReq.setLines(lines);
            financeService.post(voucherReq);
            // 应付账款：按入库金额生成，到期日 = 入库日 + 账期（M38）
            ArapCreateRequest apReq = new ArapCreateRequest();
            apReq.setPartnerId(receive.getSupplierId());
            apReq.setBizType("PURCHASE_RECEIVE");
            apReq.setBizId(receive.getId());
            apReq.setBizNo(receive.getDocNo());
            apReq.setAmount(payableAmount);
            // 价税拆分只落库做分析（M144）：结算/账龄/资金计划仍用含税 amount
            apReq.setNetAmount(netTotal);
            apReq.setTaxAmount(taxTotal);
            // 账龄基准日 = 入库日，不是审核时刻（M50）
            apReq.setBizDate(receive.getReceiveDate());
            apReq.setDueDate(receive.getReceiveDate() == null ? null
                    : receive.getReceiveDate().plusDays(paymentTermDays(receive.getOrderId(), receive.getSupplierId())));
            apReq.setRemark("采购入库生成应付：" + receive.getDocNo());
            arapService.ensurePayable(apReq);
        }
    }

    /**
     * 账期天数（M38）：订单级 paymentDays 覆盖供应商默认账期，缺省 30 天。
     * <p>入库单可能未关联订单，供应商也可能已被软删——都退到下一层，不能 500。
     * <p>「供应商 → 天数」这一段收敛到 {@link PaymentTerms}（M62）：委外加工费也要同一口径。
     */
    /**
     * 入库成本单价 = 不含税金额 ÷ 数量（4 位，M144）。
     * <p>历史行 {@code net_amount} 为 NULL 时兜底成含税金额 → 单价等于 {@code price}，与 M144 之前完全一致；
     * 所以这条改动不会让老批次成本漂移，只是让新批次按净额入账。
     */
    private BigDecimal netUnitPrice(PurchaseReceiveItem item) {
        BigDecimal qty = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
        if (qty.signum() == 0) {
            return item.getPrice();
        }
        BigDecimal net = com.yichen.common.util.TaxSplit
                .ofRow(item.getAmount(), item.getNetAmount(), item.getTaxAmount()).net();
        return net.divide(qty, 4, java.math.RoundingMode.HALF_UP);
    }

    private int paymentTermDays(Long orderId, Long supplierId) {
        if (orderId != null) {
            com.yichen.purchase.entity.PurchaseOrder order = orderMapper.selectById(orderId);
            if (order != null && order.getPaymentDays() != null) return order.getPaymentDays();
        }
        return paymentTerms.creditDays(supplierId);
    }

    @Transactional
    public void delete(Long id) {
        PurchaseReceive receive = requireReceive(id);
        // 被驳回的单可删（与请购单/采购订单同口径）：已提交的单必须在台账留痕
        if (!"DRAFT".equals(receive.getStatus()) && !"REJECTED".equals(receive.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或被驳回的入库单才能删除");
        }
        receiveItemMapper.delete(new LambdaQueryWrapper<PurchaseReceiveItem>()
                .eq(PurchaseReceiveItem::getReceiveId, id));
        receiveMapper.deleteById(id);
    }

    private PurchaseReceive requireReceive(Long id) {
        PurchaseReceive receive = receiveMapper.selectById(id);
        if (receive == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "入库单不存在");
        }
        return receive;
    }

    /** 审批规则的金额门槛按明细金额合计（入库单头没有金额列，口径与凭证/应付一致） */
    private BigDecimal totalAmount(Long id) {
        return receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                        .eq(PurchaseReceiveItem::getReceiveId, id))
                .stream()
                .map(item -> item.getAmount() == null ? BigDecimal.ZERO : item.getAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 入库单号：RK + yyyyMMdd + 3 位流水 */
    private String generateDocNo() {
        String prefix = "RK" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        PurchaseReceive max = receiveMapper.selectOne(new LambdaQueryWrapper<PurchaseReceive>()
                .likeRight(PurchaseReceive::getDocNo, prefix)
                .orderByDesc(PurchaseReceive::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
