package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.workflow.service.ApprovalEngine;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.DeliveryResponse;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesDeliveryMapper;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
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
 * 销售出库单服务：从审核通过的销售订单生成，审核时扣减库存并回写已发数量
 */
@Service
@RequiredArgsConstructor
public class SalesDeliveryService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final SalesDeliveryMapper deliveryMapper;
    private final SalesDeliveryItemMapper deliveryItemMapper;
    private final SalesOrderMapper orderMapper;
    private final SalesOrderItemMapper orderItemMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final BaseCustomerMapper customerMapper;
    /** M139 准入闸（停用 / 暂停发货） */
    private final com.yichen.base.service.CustomerService customerService;
    private final InventoryService inventoryService;
    private final FinanceService financeService;
    private final ArapService arapService;
    private final ApprovalEngine approvalEngine;
    private final SalesCreditService creditService;

    private static final String BIZ = ApprovalBizType.SALES_DELIVERY;

    public IPage<SalesDelivery> page(long pageNum, long pageSize, String keyword, String status) {
        return page(pageNum, pageSize, keyword, status, null);
    }

    /**
     * 列表：可按来源销售订单号筛（两跳：先模糊查订单拿 id，再 in 到出库单）。
     * 订单号查不到时直接返回空页——不能退化成「不筛」，否则用户以为筛了其实全量。
     */
    public IPage<SalesDelivery> page(long pageNum, long pageSize, String keyword, String status,
                                     String orderNo) {
        LambdaQueryWrapper<SalesDelivery> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(SalesDelivery::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(SalesDelivery::getStatus, status);
        }
        if (StringUtils.hasText(orderNo)) {
            List<Long> orderIds = orderMapper.selectList(new LambdaQueryWrapper<SalesOrder>()
                            .select(SalesOrder::getId)
                            .like(SalesOrder::getDocNo, orderNo))
                    .stream().map(SalesOrder::getId).toList();
            if (orderIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            wrapper.in(SalesDelivery::getOrderId, orderIds);
        }
        wrapper.orderByDesc(SalesDelivery::getCreatedTime);
        IPage<SalesDelivery> page = deliveryMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillOrderNo(page.getRecords());
        return page;
    }

    /** 一次 in 查回订单号，避免按行 N+1 */
    private void fillOrderNo(List<SalesDelivery> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> orderIds = records.stream().map(SalesDelivery::getOrderId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (orderIds.isEmpty()) {
            return;
        }
        java.util.Map<Long, String> noById = orderMapper.selectBatchIds(orderIds).stream()
                .collect(java.util.stream.Collectors.toMap(SalesOrder::getId, SalesOrder::getDocNo,
                        (a, b) -> a));
        records.forEach(r -> r.setOrderNo(noById.get(r.getOrderId())));
    }

    public DeliveryResponse detail(Long id) {
        SalesDelivery delivery = deliveryMapper.selectById(id);
        if (delivery == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "出库单不存在");
        }
        List<SalesDeliveryItem> items = deliveryItemMapper.selectList(
                new LambdaQueryWrapper<SalesDeliveryItem>().eq(SalesDeliveryItem::getDeliveryId, id)
                        .orderByAsc(SalesDeliveryItem::getId));
        fillOrderNo(List.of(delivery));
        return DeliveryResponse.of(delivery, items);
    }

    /**
     * 从销售订单生成出库单（草稿）：只允许 APPROVED 订单
     */
    @Transactional
    public SalesDelivery create(DeliveryRequest req) {
        if (req.getOrderId() == null || req.getWarehouseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "销售订单和仓库不能为空");
        }
        SalesOrder order = orderMapper.selectById(req.getOrderId());
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "销售订单不存在");
        }
        if (!"APPROVED".equals(order.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已审核的销售订单才能生成出库单");
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(req.getWarehouseId());
        if (warehouse == null || !"ENABLED".equals(warehouse.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在或已停用");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库明细不能为空");
        }

        SalesDelivery delivery = new SalesDelivery();
        delivery.setOrderId(order.getId());
        delivery.setCustomerId(order.getCustomerId());
        delivery.setWarehouseId(req.getWarehouseId());
        delivery.setDeliveryDate(req.getDeliveryDate() != null ? req.getDeliveryDate() : LocalDate.now());
        delivery.setRemark(req.getRemark());
        delivery.setStatus("DRAFT");
        delivery.setDocNo(generateDocNo());
        deliveryMapper.insert(delivery);

        BigDecimal totalQty = BigDecimal.ZERO;
        for (DeliveryRequest.Item reqItem : req.getItems()) {
            if (reqItem.getOrderItemId() == null || reqItem.getQuantity() == null
                    || reqItem.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "出库明细的订单行和数量必须有效");
            }
            SalesOrderItem orderItem = orderItemMapper.selectById(reqItem.getOrderItemId());
            if (orderItem == null || !orderItem.getOrderId().equals(order.getId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "订单行不属于该销售订单");
            }
            // 创建时按可发数量校验超发（草稿单不占额度，审核时再严格校验）
            BigDecimal allowable = allowableToDeliver(orderItem);
            if (allowable.compareTo(reqItem.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "出库数量超过订单行可发数量（可发 " + allowable.toPlainString() + "）");
            }

            SalesDeliveryItem item = new SalesDeliveryItem();
            item.setDeliveryId(delivery.getId());
            item.setOrderItemId(orderItem.getId());
            item.setMaterialId(orderItem.getMaterialId());
            // M16-B：空批次存 null（不是 DEFAULT），审核时才按 FIFO 自动分配
            item.setBatchNo(org.springframework.util.StringUtils.hasText(reqItem.getBatchNo())
                    ? InventoryService.normalizeBatch(reqItem.getBatchNo()) : null);
            item.setSerialNos(reqItem.getSerialNos());
            item.setQuantity(reqItem.getQuantity());
            item.setPrice(orderItem.getPrice());
            BigDecimal entryAmount = reqItem.getQuantity().multiply(orderItem.getPrice());
            // 税率与金额口径都继承订单行快照（M145/M146 D2）：不重新读物料、不按单据头重取口径，
            // 上游改了税率或口径也不该让已下单的行金额漂移。amount 恒为含税合计（D1）
            BigDecimal rate = com.yichen.common.util.TaxSplit.rateOf(orderItem.getTaxRate());
            String mode = com.yichen.common.util.TaxMode.normalize(orderItem.getTaxMode());
            boolean exclusive = com.yichen.common.util.TaxMode.isExclusive(mode);
            com.yichen.common.util.TaxSplit.Split salesSplit = exclusive
                    ? com.yichen.common.util.TaxSplit.ofExclusive(entryAmount, rate)
                    : com.yichen.common.util.TaxSplit.of(entryAmount, rate);
            item.setAmount(exclusive ? salesSplit.net().add(salesSplit.tax()) : entryAmount);
            item.setTaxRate(rate);
            item.setTaxMode(mode);
            item.setNetAmount(salesSplit.net());
            item.setTaxAmount(salesSplit.tax());
            item.setRemark(reqItem.getRemark());
            item.setRowStatus("NORMAL");
            deliveryItemMapper.insert(item);
            totalQty = totalQty.add(item.getQuantity());
        }
        delivery.setTotalQty(totalQty);
        deliveryMapper.updateById(delivery);
        return delivery;
    }

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     * 没配规则时仍是点一次直接出库，既有链路不受影响。
     */
    @Transactional
    public void approve(Long id) {
        SalesDelivery delivery = requireDelivery(id);
        if ("SUBMITTED".equals(delivery.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!"DRAFT".equals(delivery.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的出库单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, delivery.getDocNo(), totalAmount(id),
                ApprovalBizType.SOURCE_MANUAL)) {
            markApproved(id);
            return;
        }
        delivery.setStatus("SUBMITTED");
        deliveryMapper.updateById(delivery);
    }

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
        SalesDelivery delivery = requireDelivery(id);
        if (!"SUBMITTED".equals(delivery.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的出库单才能驳回");
        }
        delivery.setStatus("REJECTED");
        delivery.setAuditorId(currentUserId());
        delivery.setAuditTime(LocalDateTime.now());
        deliveryMapper.updateById(delivery);
    }

    /**
     * 过账出库：DRAFT/SUBMITTED -> APPROVED，扣减库存（不足报 30001）、写流水、回写订单行已发数量
     */
    @Transactional
    public void markApproved(Long id) {
        SalesDelivery delivery = requireDelivery(id);
        if (!"DRAFT".equals(delivery.getStatus()) && !"SUBMITTED".equals(delivery.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的出库单才能审核");
        }
        List<SalesDeliveryItem> items = deliveryItemMapper.selectList(
                new LambdaQueryWrapper<SalesDeliveryItem>().eq(SalesDeliveryItem::getDeliveryId, id));
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库单没有明细");
        }

        // M139 准入闸：停用 30009 / 暂停发货 30010。放在信用闸之前、扣库存之前——
        // 「暂停发货」的语义就是拦住履约中的出货，只拦建单等于没做；而拒单时库存必须未动。
        customerService.requireShippable(delivery.getCustomerId());

        // M47 信用闸（最后一道）：真正发货前的检查。放在扣库存之前——拒单时库存必须未动，
        // 否则日志里出现「先扣后回滚」会让真机排查误判。本单金额不加（订单余量已含本单待发量，设计 §5②）
        // M103：传本单来源订单，该订单有生效放行单时额度闸放行（逾期仍拦）
        creditService.assertAllowed(delivery.getCustomerId(), BigDecimal.ZERO, null, delivery.getOrderId());

        // 自动记账分录（收入确认 + 成本结转，两组借贷各自平衡）
        List<VoucherPostRequest.Line> voucherLines = new ArrayList<>();
        BigDecimal revenueTotal = BigDecimal.ZERO;
        // M145：应收金额仍是含税合计（D7），净额/税额只做分析用；退货冲减时两者必须同步回减
        BigDecimal netTotal = BigDecimal.ZERO;
        BigDecimal taxTotal = BigDecimal.ZERO;

        for (SalesDeliveryItem item : items) {
            // 审核时再次校验超发（多张草稿排队时先审先得）
            SalesOrderItem orderItem = orderItemMapper.selectById(item.getOrderItemId());
            if (orderItem == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "来源订单行不存在");
            }
            BigDecimal delivered = orderItem.getDeliveredQty() == null
                    ? BigDecimal.ZERO : orderItem.getDeliveredQty();
            BigDecimal allowable = allowableToDeliver(orderItem);
            if (allowable.compareTo(item.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "出库数量超过订单行可发数量（可发 " + allowable.toPlainString() + "）");
            }
            // 扣减库存（不足抛 30001，整个事务回滚）：指定批次只扣该批，未指定跨批 FIFO 分配
            com.yichen.inventory.dto.IssueResult issue = inventoryService.issueForLine(item.getMaterialId(),
                    delivery.getWarehouseId(), item.getBatchNo(), item.getSerialNos(), item.getQuantity(),
                    "SALE_OUT", "SALES_DELIVERY", delivery.getId(), delivery.getDocNo());
            // 回写实际出库批次，便于事后追溯「这批货到底出的哪几批」
            boolean batchChanged = !issue.batchNos().equals(item.getBatchNo());
            if (batchChanged) {
                item.setBatchNo(issue.batchNos());
            }
            // M44：回写该行实际出库成本——退货「按原出库成本回冲」的唯一可靠来源（设计 §5⑤、Q9）。
            // 跨批出库时它是各批成本之和；行成本必须落库，否则事后只能按物料求和、拆不到行
            item.setCostAmount(issue.getTotalCostAmount().setScale(4, java.math.RoundingMode.HALF_UP));
            deliveryItemMapper.updateById(item);
            // 回写销售订单行已发数量
            orderItem.setDeliveredQty(delivered.add(item.getQuantity()));
            orderItemMapper.updateById(orderItem);

            // 收入分录：借 应收账款(1122) / 贷 主营业务收入(6001)
            BigDecimal revenue = item.getAmount() == null ? BigDecimal.ZERO : item.getAmount();
            // 成本分录：借 主营业务成本(6401) / 贷 库存商品(1405)
            // M16-B：一次出库可能跨多个批次、各批成本不同，直接用分配结果的总金额（不能取「最近一条流水」）
            BigDecimal cost = issue.getTotalCostAmount();
            String summary = "销售出库-" + delivery.getDocNo();
            // 价税分离（M145 D5）：收入组拆三行「借 1122 含税 / 贷 6001 净额 / 贷 2221-02 税额」。
            // 历史行 net/tax 为 NULL 时 ofRow 兜底成「税 0、净额 = 合计」，等价于 M145 之前的两行
            com.yichen.common.util.TaxSplit.Split salesSplit =
                    com.yichen.common.util.TaxSplit.ofRow(revenue, item.getNetAmount(), item.getTaxAmount());
            if (revenue.signum() > 0) {
                revenueTotal = revenueTotal.add(revenue);
                netTotal = netTotal.add(salesSplit.net());
                taxTotal = taxTotal.add(salesSplit.tax());
                VoucherPostRequest.Line ar = new VoucherPostRequest.Line();
                ar.setSubjectCode("1122");
                ar.setSummary(summary);
                ar.setDebitAmount(revenue);
                voucherLines.add(ar);
                // 坑 35：金额为 0 的分录会被 FinanceService.post 拒掉，必须逐行判断再 add
                if (salesSplit.net().signum() > 0) {
                    VoucherPostRequest.Line income = new VoucherPostRequest.Line();
                    income.setSubjectCode("6001");
                    income.setSummary(summary);
                    income.setCreditAmount(salesSplit.net());
                    voucherLines.add(income);
                }
                if (salesSplit.hasTax()) {
                    VoucherPostRequest.Line outputTax = new VoucherPostRequest.Line();
                    outputTax.setSubjectCode("2221-02");
                    outputTax.setSummary("销售销项税-" + delivery.getDocNo());
                    outputTax.setCreditAmount(salesSplit.tax());
                    voucherLines.add(outputTax);
                }
            }
            if (cost.signum() > 0) {
                VoucherPostRequest.Line cogs = new VoucherPostRequest.Line();
                cogs.setSubjectCode("6401");
                cogs.setSummary(summary);
                cogs.setDebitAmount(cost);
                voucherLines.add(cogs);
                VoucherPostRequest.Line stock = new VoucherPostRequest.Line();
                stock.setSubjectCode("1405");
                stock.setSummary(summary);
                stock.setCreditAmount(cost);
                voucherLines.add(stock);
            }
        }

        delivery.setStatus("APPROVED");
        delivery.setAuditorId(currentUserId());
        delivery.setAuditTime(LocalDateTime.now());
        deliveryMapper.updateById(delivery);

        // 自动记账（借贷不平衡或科目无效时抛异常，整个审核事务回滚）
        if (!voucherLines.isEmpty()) {
            VoucherPostRequest voucherReq = new VoucherPostRequest();
            voucherReq.setBizType("SALES_DELIVERY");
            voucherReq.setBizId(delivery.getId());
            voucherReq.setBizNo(delivery.getDocNo());
            voucherReq.setVoucherDate(delivery.getDeliveryDate());
            voucherReq.setRemark("销售出库自动记账：" + delivery.getDocNo());
            voucherReq.setLines(voucherLines);
            financeService.post(voucherReq);
        }
        // 应收账款：只有确认了收入才生成。
        // 售价为 0 的出库（赠品、样品、零价补发）仍需结转成本，但 0 元应收会在账龄里长期挂零、
        // 且 ensureReceivable 会以「金额无效」10001 把整单审核回滚（— 与坑 45「0 金额不要塞给下游」同源）
        if (revenueTotal.signum() > 0) {
            ArapCreateRequest arReq = new ArapCreateRequest();
            arReq.setPartnerId(delivery.getCustomerId());
            arReq.setBizType("SALES_DELIVERY");
            arReq.setBizId(delivery.getId());
            arReq.setBizNo(delivery.getDocNo());
            arReq.setAmount(revenueTotal);
            // M145 D7：amount 仍含税（账龄/信用/资金计划读它），net/tax 只供分析与报表
            arReq.setNetAmount(netTotal);
            arReq.setTaxAmount(taxTotal);
            // 账龄基准日 = 出库日，不是审核时刻（M50）
            arReq.setBizDate(delivery.getDeliveryDate());
            arReq.setDueDate(delivery.getDeliveryDate() == null ? null
                    : delivery.getDeliveryDate().plusDays(paymentTermDays(delivery.getOrderId(), delivery.getCustomerId())));
            // 业务员快照：订单签单人 → 客户归属 → null（M84 D3）。
            // 取不到不许抛异常：归属是记账的附加信息，不该把出库业务拦死（坑 65）
            arReq.setSalesmanId(resolveSalesmanId(delivery.getOrderId(), delivery.getCustomerId()));
            arReq.setRemark("销售出库生成应收：" + delivery.getDocNo());
            arapService.ensureReceivable(arReq);
        }
    }

    /**
     * 应收业务员快照（M84 D3）：订单签单人 → 客户归属 → {@code null}（未分派）。
     *
     * <p>订单优先于客户：客户归属是「这个客户现在归谁跟」，超过一单的签单人可能是另一个人的功劳，
     * 订单上明确指定了就以订单为准。
     * <p>订单/客户都查不到（直接出库、客户被软删）时返回 null，<b>不抛异常</b>——
     * 这笔账只是归「未分派」，之后可以用补录接口挂到人头上，绝不让出库失败。
     */
    private Long resolveSalesmanId(Long orderId, Long customerId) {
        if (orderId != null) {
            com.yichen.sales.entity.SalesOrder order = orderMapper.selectById(orderId);
            if (order != null && order.getSalesmanId() != null) return order.getSalesmanId();
        }
        if (customerId != null) {
            BaseCustomer customer = customerMapper.selectById(customerId);
            if (customer != null && customer.getSalesmanId() != null) return customer.getSalesmanId();
        }
        return null;
    }

    /**
     * 账期天数（M38）：订单级 paymentDays 覆盖客户默认账期，缺省 30 天。
     * <p>订单可能是未关联订单的直接出库（补发/样品），客户也可能已被软删——两者都退到下一层，不能 500。
     */
    private int paymentTermDays(Long orderId, Long customerId) {
        if (orderId != null) {
            com.yichen.sales.entity.SalesOrder order = orderMapper.selectById(orderId);
            if (order != null && order.getPaymentDays() != null) return order.getPaymentDays();
        }
        if (customerId != null) {
            BaseCustomer customer = customerMapper.selectById(customerId);
            if (customer != null && customer.getCreditDays() != null) return customer.getCreditDays();
        }
        return 30;
    }

    @Transactional
    public void delete(Long id) {
        SalesDelivery delivery = requireDelivery(id);
        // 被驳回的单可删：已提交的单必须在台账留痕
        if (!"DRAFT".equals(delivery.getStatus()) && !"REJECTED".equals(delivery.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或被驳回的出库单才能删除");
        }
        deliveryItemMapper.delete(new LambdaQueryWrapper<SalesDeliveryItem>()
                .eq(SalesDeliveryItem::getDeliveryId, id));
        deliveryMapper.deleteById(id);
    }

    private SalesDelivery requireDelivery(Long id) {
        SalesDelivery delivery = deliveryMapper.selectById(id);
        if (delivery == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "出库单不存在");
        }
        return delivery;
    }

    /**
     * 可发数量（M44）：{@code 订单数量 − 已发数量 + 该订单行已退货数量}。
     *
     * <p>销售退货<b>不回减</b>{@code delivered_qty}（它是 M29 承诺达成率的唯一真值、也是 M24-A
     * {@code open-items} 的取数依据，回减会追溯改写历史达成率并让退回的货重新变成 MRP 需求），
     * 改为在这里认「已退数量」——退回的货因此可以补发（设计 §5③、Q6）。</p>
     */
    private BigDecimal allowableToDeliver(SalesOrderItem orderItem) {
        BigDecimal ordered = orderItem.getQuantity() == null ? BigDecimal.ZERO : orderItem.getQuantity();
        BigDecimal delivered = orderItem.getDeliveredQty() == null ? BigDecimal.ZERO : orderItem.getDeliveredQty();
        BigDecimal returned = orderItem.getId() == null ? BigDecimal.ZERO
                : deliveryItemMapper.sumReturnedByOrderItem(orderItem.getId());
        if (returned == null) {
            returned = BigDecimal.ZERO;
        }
        return ordered.subtract(delivered).add(returned);
    }

    /** 审批规则的金额门槛按明细金额合计（出库单头只有数量，与采购入库同口径） */
    private BigDecimal totalAmount(Long id) {
        return deliveryItemMapper.selectList(new LambdaQueryWrapper<SalesDeliveryItem>()
                        .eq(SalesDeliveryItem::getDeliveryId, id))
                .stream()
                .map(item -> item.getAmount() == null ? BigDecimal.ZERO : item.getAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 出库单号：SD + yyyyMMdd + 3 位流水 */
    private String generateDocNo() {
        String prefix = "SD" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        SalesDelivery max = deliveryMapper.selectOne(new LambdaQueryWrapper<SalesDelivery>()
                .likeRight(SalesDelivery::getDocNo, prefix)
                .orderByDesc(SalesDelivery::getDocNo)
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
