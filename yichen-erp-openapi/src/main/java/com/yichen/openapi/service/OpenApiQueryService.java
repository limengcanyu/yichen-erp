package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.dto.SerialAvailableView;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.SerialService;
import com.yichen.common.BusinessException;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.ApprovalTraceInfo;
import com.yichen.common.spi.ApprovalTracePort;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.openapi.dto.InventoryCostView;
import com.yichen.openapi.dto.OpenSalesItemView;
import com.yichen.openapi.dto.OpenPage;
import com.yichen.openapi.dto.OpenStockSummaryView;
import com.yichen.openapi.dto.PurchaseInTransitBucketView;
import com.yichen.openapi.dto.PurchaseInTransitView;
import com.yichen.openapi.dto.RequisitionProgressView;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.entity.PurchaseRequisitionItem;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.mapper.PurchaseRequisitionItemMapper;
import com.yichen.purchase.mapper.PurchaseRequisitionMapper;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 开放平台只读同步查询：统一分页上限与增量更新时间过滤
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpenApiQueryService {

    private static final long MAX_PAGE_SIZE = 200;

    private final BaseMaterialMapper materialMapper;
    private final BaseCustomerMapper customerMapper;
    private final BaseSupplierMapper supplierMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InvStockMapper stockMapper;
    private final InvTransactionMapper transactionMapper;
    private final PurchaseOrderMapper purchaseOrderMapper;
    private final SalesOrderMapper salesOrderMapper;
    private final SalesOrderItemMapper salesOrderItemMapper;
    private final PurchaseRequisitionMapper requisitionMapper;
    private final PurchaseRequisitionItemMapper requisitionItemMapper;
    private final PurchaseOrderItemMapper purchaseOrderItemMapper;
    private final SerialService serialService;

    /** 审批链快照（M31）：workflow 未安装时为空，接口照常返回、审批字段留 NONE */
    private final ObjectProvider<ApprovalTracePort> approvalTracePort;

    /**
     * 可选序列号（M67）：直接委托 {@link SerialService#availableForIssue}，
     * 不在这里再写一遍「什么算可用」——口径一旦分两处，MES 看到的就是第三个数。
     */
    public List<SerialAvailableView> serials(Long materialId, Long warehouseId, String keyword, int limit) {
        return serialService.availableForIssue(materialId, warehouseId, keyword, limit);
    }

    public OpenPage<BaseMaterial> materials(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseMaterial> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseMaterial::getCode, keyword)
                    .or().like(BaseMaterial::getName, keyword)
                    .or().like(BaseMaterial::getSpec, keyword));
        }
        applyTime(w, after, BaseMaterial::getUpdatedTime, BaseMaterial::getId);
        return OpenPage.of(materialMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<BaseCustomer> customers(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseCustomer> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseCustomer::getCode, keyword)
                    .or().like(BaseCustomer::getName, keyword)
                    .or().like(BaseCustomer::getPhone, keyword));
        }
        applyTime(w, after, BaseCustomer::getUpdatedTime, BaseCustomer::getId);
        return OpenPage.of(customerMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<BaseSupplier> suppliers(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseSupplier> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseSupplier::getCode, keyword)
                    .or().like(BaseSupplier::getName, keyword)
                    .or().like(BaseSupplier::getPhone, keyword));
        }
        applyTime(w, after, BaseSupplier::getUpdatedTime, BaseSupplier::getId);
        return OpenPage.of(supplierMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<BaseWarehouse> warehouses(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseWarehouse> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseWarehouse::getCode, keyword).or().like(BaseWarehouse::getName, keyword));
        }
        applyTime(w, after, BaseWarehouse::getUpdatedTime, BaseWarehouse::getId);
        return OpenPage.of(warehouseMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<InvStock> stocks(long pageNum, long pageSize, Long materialId,
                                     Long warehouseId, LocalDateTime after) {
        LambdaQueryWrapper<InvStock> w = new LambdaQueryWrapper<>();
        if (materialId != null) w.eq(InvStock::getMaterialId, materialId);
        if (warehouseId != null) w.eq(InvStock::getWarehouseId, warehouseId);
        applyTime(w, after, InvStock::getUpdatedTime, InvStock::getId);
        return OpenPage.of(stockMapper.selectPage(page(pageNum, pageSize), w));
    }

    /**
     * 按物料批量汇总库存（M24-B）：MRP 净需求抵减的第一来源。
     *
     * <p>跨仓跨批求和，只回<b>有台账行</b>的物料——没返回 = 结存 0，这是库存的业务语义，
     * 与「成本回读缺失单号不补空行」不同。可用量只算 {@code quantity}（非限制），
     * 质检/冻结单独返回、不进可用量；不扣 {@code locked_qty}，与库存台账「可用量」列同口径。
     *
     * <p>超过 50 个直接报错而不是静默截断——「以为抵了库存其实只抵了一半」比查不出来更糟。
     */
    public List<OpenStockSummaryView> stockSummary(List<Long> materialIds) {
        List<Long> wanted = materialIds == null ? List.of() : materialIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        if (wanted.size() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料最多 50 个，本次 " + wanted.size() + " 个");
        }
        List<InvStock> rows = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .in(InvStock::getMaterialId, wanted));
        Map<Long, OpenStockSummaryView> map = new LinkedHashMap<>();
        for (InvStock row : rows) {
            OpenStockSummaryView view = map.computeIfAbsent(row.getMaterialId(), id -> {
                OpenStockSummaryView v = new OpenStockSummaryView();
                v.setMaterialId(id);
                return v;
            });
            view.setAvailableQty(view.getAvailableQty().add(nz(row.getQuantity())));
            view.setQcQty(view.getQcQty().add(nz(row.getQcQty())));
            view.setBlockedQty(view.getBlockedQty().add(nz(row.getBlockedQty())));
        }
        return new ArrayList<>(map.values());
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /**
     * 按业务单号批量读成本（M21-A）：MES 回填历史发料/退料/报废金额、以及事后对账用。
     *
     * 一个单号可能对应多行流水（一张领料单多行 → 多次 outbound，都带同一个 externalNo），
     * 所以返回的是流水列表；查不到的单号不补空行。
     * 超过 50 个直接报错而不是静默截断 —— 「以为查全了其实只查了前 50 个」比查不出来更糟。
     */
    public List<InventoryCostView> transactionCosts(List<String> bizNos) {
        List<String> wanted = bizNos == null ? List.of() : bizNos.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        if (wanted.size() > 50) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单号最多 50 个，本次 " + wanted.size() + " 个");
        }
        List<InvTransaction> rows = transactionMapper.selectList(
                new LambdaQueryWrapper<InvTransaction>()
                        .in(InvTransaction::getBizNo, wanted)
                        .orderByAsc(InvTransaction::getTransTime)
                        .orderByAsc(InvTransaction::getId));
        List<InventoryCostView> views = new ArrayList<>(rows.size());
        for (InvTransaction t : rows) {
            BigDecimal qty = t.getQuantity() == null ? BigDecimal.ZERO : t.getQuantity();
            boolean out = qty.signum() < 0;
            BigDecimal absQty = qty.abs();
            BigDecimal amount = t.getCostAmount() == null ? BigDecimal.ZERO : t.getCostAmount().abs();
            InventoryCostView v = new InventoryCostView();
            v.setBizNo(t.getBizNo());
            v.setMaterialId(t.getMaterialId());
            v.setWarehouseId(t.getWarehouseId());
            v.setBatchNo(t.getBatchNo());
            v.setQuantity(absQty);
            v.setDirection(out ? "OUT" : "IN");
            // 跨批不同价时金额才是真值，单位成本只是均价；数量为 0 时给 0 而不是除零
            v.setUnitCost(absQty.signum() == 0 ? BigDecimal.ZERO
                    : amount.divide(absQty, 6, java.math.RoundingMode.HALF_UP));
            v.setCostAmount(amount);
            v.setTransTime(t.getTransTime());
            views.add(v);
        }
        return views;
    }

    public OpenPage<PurchaseOrder> purchaseOrders(long pageNum, long pageSize, String keyword,
                                                  String status, LocalDateTime after) {
        LambdaQueryWrapper<PurchaseOrder> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) w.like(PurchaseOrder::getDocNo, keyword);
        if (StringUtils.hasText(status)) w.eq(PurchaseOrder::getStatus, status);
        applyTime(w, after, PurchaseOrder::getUpdatedTime, PurchaseOrder::getId);
        return OpenPage.of(purchaseOrderMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<SalesOrder> salesOrders(long pageNum, long pageSize, String keyword,
                                            String status, LocalDateTime after) {
        LambdaQueryWrapper<SalesOrder> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) w.like(SalesOrder::getDocNo, keyword);
        if (StringUtils.hasText(status)) w.eq(SalesOrder::getStatus, status);
        applyTime(w, after, SalesOrder::getUpdatedTime, SalesOrder::getId);
        return OpenPage.of(salesOrderMapper.selectPage(page(pageNum, pageSize), w));
    }

    /**
     * 待交销售订单行（M24-A）：已审核订单里仍有未交量的行，按交期区间筛。
     *
     * <p>需求日取行交期；行为空时退回订单日期并置 dateFallback=true——MRP 每行都必须有需求日，
     * 「交期空」被静默过滤掉会让需求在两次查询里凭空消失。
     * 已交完（openQty ≤ 0）、订单非 APPROVED、行已关闭的一律不回。
     */
    public OpenPage<OpenSalesItemView> openSalesItems(long pageNum, long pageSize,
                                                     LocalDate from, LocalDate to) {
        LambdaQueryWrapper<SalesOrder> orderW = new LambdaQueryWrapper<SalesOrder>()
                .eq(SalesOrder::getStatus, "APPROVED")
                .orderByAsc(SalesOrder::getId);
        List<SalesOrder> orders = salesOrderMapper.selectList(orderW);
        if (orders.isEmpty()) {
            return emptyPage(pageNum, pageSize);
        }
        Map<Long, SalesOrder> orderById = orders.stream()
                .collect(Collectors.toMap(SalesOrder::getId, o -> o, (a, b) -> a));

        LambdaQueryWrapper<SalesOrderItem> itemW = new LambdaQueryWrapper<SalesOrderItem>()
                .in(SalesOrderItem::getOrderId, orderById.keySet())
                .apply("COALESCE(delivered_qty, 0) < quantity")
                .orderByAsc(SalesOrderItem::getId);
        List<SalesOrderItem> items = salesOrderItemMapper.selectList(itemW);
        if (items.isEmpty()) {
            return emptyPage(pageNum, pageSize);
        }

        Set<Long> materialIds = items.stream().map(SalesOrderItem::getMaterialId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, BaseMaterial> materials = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                        .collect(Collectors.toMap(BaseMaterial::getId, m -> m, (a, b) -> a));
        Set<Long> customerIds = orders.stream().map(SalesOrder::getCustomerId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, BaseCustomer> customers = customerIds.isEmpty() ? Map.of()
                : customerMapper.selectBatchIds(customerIds).stream()
                        .collect(Collectors.toMap(BaseCustomer::getId, c -> c, (a, b) -> a));
        List<OpenSalesItemView> views = new ArrayList<>();
        for (SalesOrderItem item : items) {
            SalesOrder order = orderById.get(item.getOrderId());
            if (order == null) {
                continue;
            }
            LocalDate needDate = item.getDeliveryDate() != null ? item.getDeliveryDate() : order.getOrderDate();
            boolean fallback = item.getDeliveryDate() == null;
            if (needDate == null) {
                // 行交期与订单日期都缺失：没有需求日就没法排先后，直接跳过（历史脏数据兜底）
                continue;
            }
            if (from != null && needDate.isBefore(from)) {
                continue;
            }
            if (to != null && needDate.isAfter(to)) {
                continue;
            }
            BaseMaterial material = materials.get(item.getMaterialId());
            BaseCustomer customer = customers.get(order.getCustomerId());
            OpenSalesItemView v = new OpenSalesItemView();
            v.setOrderNo(order.getDocNo());
            v.setItemId(item.getId());
            v.setMaterialId(item.getMaterialId());
            v.setMaterialCode(material == null ? null : material.getCode());
            v.setMaterialName(material == null ? null : material.getName());
            v.setUnit(material == null ? null : material.getUnit());
            v.setOrderQty(item.getQuantity());
            v.setDeliveredQty(item.getDeliveredQty() == null ? BigDecimal.ZERO : item.getDeliveredQty());
            v.setOpenQty(item.getQuantity().subtract(v.getDeliveredQty()));
            v.setDeliveryDate(needDate);
            v.setDateFallback(fallback);
            v.setPromisedDate(item.getPromisedDate());
            v.setCustomerCode(customer == null ? null : customer.getCode());
            v.setCustomerName(customer == null ? null : customer.getName());
            v.setPrice(item.getPrice());
            views.add(v);
        }
        long total = views.size();
        long size = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
        long current = Math.max(pageNum, 1);
        int start = (int) Math.min((current - 1) * size, total);
        int stop = (int) Math.min(start + size, total);
        OpenPage<OpenSalesItemView> page = new OpenPage<>();
        page.setRecords(views.subList(start, stop));
        page.setTotal(total);
        page.setPageNum(current);
        page.setPageSize(size);
        return page;
    }

    private <T> OpenPage<T> emptyPage(long pageNum, long pageSize) {
        OpenPage<T> page = new OpenPage<>();
        page.setRecords(List.of());
        page.setTotal(0);
        page.setPageNum(Math.max(pageNum, 1));
        page.setPageSize(Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE));
        return page;
    }

    /**
     * 水位过滤 + 排序。
     *
     * <p><b>{@code orderByAsc(column)} 后面必须再补 {@code orderByAsc(id)}</b>（M93 D17）：
     * 增量同步的客户端用「固定水位 + offset 翻页」，同一毫秒写入的多行在只按时间列排序时
     * 顺序不稳定——翻页途中数据库给两份不同的排序，中间的行走丢，而水位前移之后它<b>永远不会再被拉到</b>。
     * M93 一次导入 5000 行必然产生成批的同毫秒 {@code updated_time}，把这个隐患放大了。
     *
     * @param column   时间列
     * @param idColumn 主键列（雪花 id，单调递增）——二级排序用，各实体自己的 {@code getId}
     */
    private <T> void applyTime(LambdaQueryWrapper<T> w, LocalDateTime after,
                               com.baomidou.mybatisplus.core.toolkit.support.SFunction<T, ?> column,
                               com.baomidou.mybatisplus.core.toolkit.support.SFunction<T, ?> idColumn) {
        if (after != null) {
            w.ge(column, after).orderByAsc(column).orderByAsc(idColumn);
        } else {
            w.orderByDesc(column).orderByDesc(idColumn);
        }
    }

    /**
     * 采购申请执行进度：PR 状态 → 转出的 PO → 已入库数量。
     *
     * <p>入库量按**物料**对齐（PR 与 PO 行取交集），不用 PO 总量，避免一张 PR 转多张 PO 时错配；
     * 查不到的 docNo 给 status = MISSING（被删除或不属于本租户），让调用方能区分「没查到」与「没转单」。
     */
    public List<RequisitionProgressView> requisitionProgress(List<String> docNos) {
        List<String> wanted = docNos == null ? List.of() : docNos.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .limit(20)
                .toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        List<PurchaseRequisition> requisitions = requisitionMapper.selectList(
                new LambdaQueryWrapper<PurchaseRequisition>().in(PurchaseRequisition::getDocNo, wanted));
        Map<String, PurchaseRequisition> byDocNo = new HashMap<>();
        for (PurchaseRequisition r : requisitions) {
            byDocNo.put(r.getDocNo(), r);
        }

        // PR 行：按 requisitionId 聚数量并按物料记账
        List<Long> requisitionIds = requisitions.stream().map(PurchaseRequisition::getId).toList();
        Map<Long, List<PurchaseRequisitionItem>> itemsByReq = new HashMap<>();
        if (!requisitionIds.isEmpty()) {
            for (PurchaseRequisitionItem item : requisitionItemMapper.selectList(
                    new LambdaQueryWrapper<PurchaseRequisitionItem>()
                            .in(PurchaseRequisitionItem::getRequisitionId, requisitionIds))) {
                itemsByReq.computeIfAbsent(item.getRequisitionId(), k -> new ArrayList<>()).add(item);
            }
        }

        // PO 行：按 orderId 聚已入库量（material → receivedQty）。
        // 转单可能按供应商拆成多张（converted_order_nos），全部算进来，否则拆单后入库进度会少算。
        Set<Long> orderIds = new LinkedHashSet<>();
        Set<String> orderDocNos = new LinkedHashSet<>();
        for (PurchaseRequisition r : requisitions) {
            orderDocNos.addAll(relatedOrderDocNos(r));
            if (r.getConvertedOrderId() != null) {
                orderIds.add(r.getConvertedOrderId());
            }
        }
        Map<Long, PurchaseOrder> orderById = new HashMap<>();
        Map<String, PurchaseOrder> orderByDocNo = new HashMap<>();
        if (!orderDocNos.isEmpty()) {
            for (PurchaseOrder order : purchaseOrderMapper.selectList(
                    new LambdaQueryWrapper<PurchaseOrder>().in(PurchaseOrder::getDocNo, orderDocNos))) {
                orderByDocNo.put(order.getDocNo(), order);
                orderIds.add(order.getId());
            }
        }
        Map<Long, Map<Long, BigDecimal>> receivedByOrderMaterial = new HashMap<>();
        if (!orderIds.isEmpty()) {
            for (PurchaseOrder order : purchaseOrderMapper.selectBatchIds(orderIds)) {
                orderById.put(order.getId(), order);
            }
            for (PurchaseOrderItem item : purchaseOrderItemMapper.selectList(
                    new LambdaQueryWrapper<PurchaseOrderItem>().in(PurchaseOrderItem::getOrderId, orderIds))) {
                BigDecimal received = item.getReceivedQty() == null ? BigDecimal.ZERO : item.getReceivedQty();
                receivedByOrderMaterial
                        .computeIfAbsent(item.getOrderId(), k -> new HashMap<>())
                        .merge(item.getMaterialId(), received, BigDecimal::add);
            }
        }

        Map<String, RequisitionProgressView> result = new LinkedHashMap<>();
        for (String docNo : wanted) {
            PurchaseRequisition r = byDocNo.get(docNo);
            if (r == null) {
                result.put(docNo, missing(docNo));
                continue;
            }
            RequisitionProgressView view = new RequisitionProgressView();
            view.setDocNo(r.getDocNo());
            view.setStatus(r.getStatus());
            view.setClosed("CLOSED".equals(r.getStatus()));

            List<PurchaseRequisitionItem> items = itemsByReq.getOrDefault(r.getId(), Collections.emptyList());
            BigDecimal requested = BigDecimal.ZERO;
            Set<Long> materials = new LinkedHashSet<>();
            for (PurchaseRequisitionItem item : items) {
                requested = requested.add(item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity());
                materials.add(item.getMaterialId());
            }
            view.setRequestedQty(requested);
            BigDecimal converted = BigDecimal.ZERO;
            for (PurchaseRequisitionItem item : items) {
                converted = converted.add(item.getConvertedQty() == null ? BigDecimal.ZERO : item.getConvertedQty());
            }
            view.setConvertedQty(converted);
            view.setRemainingQty(requested.subtract(converted));

            // 关联 PO：docNo 全量（拆单）→ 订单 id；没有任何单号时退回 convertedOrderId
            List<PurchaseOrder> relatedOrders = new ArrayList<>();
            Set<Long> seenIds = new LinkedHashSet<>();
            for (String orderDocNo : relatedOrderDocNos(r)) {
                PurchaseOrder order = orderByDocNo.get(orderDocNo);
                if (order != null && seenIds.add(order.getId())) {
                    relatedOrders.add(order);
                }
            }
            if (r.getConvertedOrderId() != null) {
                PurchaseOrder order = orderById.get(r.getConvertedOrderId());
                if (order != null && seenIds.add(order.getId())) {
                    relatedOrders.add(order);
                }
            }
            if (!relatedOrders.isEmpty()) {
                view.setOrderNo(relatedOrders.stream().map(PurchaseOrder::getDocNo)
                        .collect(Collectors.joining(",")));
                view.setOrderStatus(relatedOrders.stream().map(PurchaseOrder::getStatus)
                        .filter(Objects::nonNull).distinct().collect(Collectors.joining("/")));
                BigDecimal received = BigDecimal.ZERO;
                for (PurchaseOrder order : relatedOrders) {
                    Map<Long, BigDecimal> byMaterial =
                            receivedByOrderMaterial.getOrDefault(order.getId(), Map.of());
                    for (Long materialId : materials) {
                        received = received.add(byMaterial.getOrDefault(materialId, BigDecimal.ZERO));
                    }
                }
                view.setReceivedQty(received);
            } else {
                view.setReceivedQty(BigDecimal.ZERO);
            }
            result.put(docNo, view);
        }
        applyApprovalTrace(result, requisitions);
        return new ArrayList<>(result.values());
    }

    /**
     * 回填审批链快照（M31）：一次批量取，缺失或异常一律降级为 NONE。
     *
     * <p>审批状态的权威在 ERP，MES 只在打开页面时现查、不落库；这里失败不能影响
     * 「单据状态 / 转单 / 入库」这些主信息，否则一个审批模块的问题会把整张进度表打成「状态未知」。</p>
     */
    private void applyApprovalTrace(Map<String, RequisitionProgressView> result,
                                    List<PurchaseRequisition> requisitions) {
        for (RequisitionProgressView view : result.values()) {
            view.setApprovalStatus(ApprovalTracePort.NONE);
        }
        if (requisitions.isEmpty()) {
            return;
        }
        ApprovalTracePort port = approvalTracePort.getIfAvailable();
        if (port == null) {
            return;
        }
        Map<Long, RequisitionProgressView> viewById = new HashMap<>();
        Map<String, RequisitionProgressView> viewByDocNo = new HashMap<>();
        for (RequisitionProgressView view : result.values()) {
            viewByDocNo.put(view.getDocNo(), view);
        }
        for (PurchaseRequisition requisition : requisitions) {
            RequisitionProgressView view = viewByDocNo.get(requisition.getDocNo());
            if (view != null) {
                viewById.put(requisition.getId(), view);
            }
        }
        Map<Long, ApprovalTraceInfo> trace;
        try {
            trace = port.trace(ApprovalBizType.PURCHASE_REQUISITION, new ArrayList<>(viewById.keySet()));
        } catch (RuntimeException e) {
            log.warn("读取采购申请审批快照失败，approvalStatus 降级为 NONE, err={}", e.getMessage());
            return;
        }
        trace.forEach((bizId, info) -> {
            RequisitionProgressView view = viewById.get(bizId);
            if (view == null || info == null) {
                return;
            }
            view.setApprovalStatus(info.approvalStatus() == null ? ApprovalTracePort.NONE : info.approvalStatus());
            view.setRuleName(info.ruleName());
            view.setCurrentStep(info.currentStep());
            view.setTotalSteps(info.totalSteps());
            view.setRejectReason(info.rejectReason());
        });
    }

    /** PR 关联的采购订单号：拆分 converted_order_nos（拆单），空则回退 converted_order_no */
    private List<String> relatedOrderDocNos(PurchaseRequisition r) {
        List<String> docNos = new ArrayList<>();
        if (StringUtils.hasText(r.getConvertedOrderNos())) {
            for (String docNo : r.getConvertedOrderNos().split(",")) {
                if (StringUtils.hasText(docNo)) {
                    docNos.add(docNo.trim());
                }
            }
        } else if (StringUtils.hasText(r.getConvertedOrderNo())) {
            docNos.add(r.getConvertedOrderNo().trim());
        }
        return docNos;
    }

    /**
     * 采购在途（按物料聚合，M12-B 契约不变）：已审核未收货的 PO 差额 + 未转单的 PR 量。
     *
     * <p>只回有在途的物料——「没返回」比「返回 0」更能表达「不需要看这一行」，
     * 但也意味着调用方必须把接口失败与真正无在途分开处理（MES 侧用 inTransitUnknown 标记）。
     */
    public List<PurchaseInTransitView> purchaseInTransit(List<Long> materialIds) {
        InTransitRaw raw = loadInTransit(normalizeWanted(materialIds));
        List<PurchaseInTransitView> result = new ArrayList<>();
        for (Long materialId : raw.wanted) {
            BigDecimal po = sumByDate(raw.poByDate.get(materialId));
            BigDecimal pr = sumByDate(raw.prByDate.get(materialId));
            BigDecimal total = po.add(pr);
            if (total.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            PurchaseInTransitView view = new PurchaseInTransitView();
            view.setMaterialId(materialId);
            view.setPurchaseOrderQty(po);
            view.setRequisitionQty(pr);
            view.setInTransitQty(total);
            view.setOpenOrderCount(raw.orderIds.getOrDefault(materialId, Set.of()).size());
            result.add(view);
        }
        return result;
    }

    /**
     * 采购在途按到货日分档（M24-F）：一行 = 一个「物料 + 到货日」桶，{@code dueDate=null} 表示未指定交期。
     *
     * <p>与 {@link #purchaseInTransit} 共用同一段取数，所以「Σ 分档量 == 汇总在途」是构造保证，
     * 不是靠两处各写一遍再对齐（两处各写必然漂移，M12-F 的 converted_qty 就是那次教训）。
     *
     * <p>只回有在途的桶，不补空行；桶数超上限直接抛错，不截断也不静默合并
     * （合并会让最后一桶的日期变成假值，MRP 会据此少算缺口）。
     */
    public List<PurchaseInTransitBucketView> purchaseInTransitDated(List<Long> materialIds) {
        InTransitRaw raw = loadInTransit(normalizeWanted(materialIds));
        int bucketCount = 0;
        for (Long materialId : raw.wanted) {
            bucketCount += raw.dateKeys(materialId).size();
        }
        if (bucketCount > MAX_IN_TRANSIT_BUCKETS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "在途日期桶过多（" + bucketCount + " > " + MAX_IN_TRANSIT_BUCKETS + "），请收窄物料范围");
        }
        List<PurchaseInTransitBucketView> result = new ArrayList<>();
        for (Long materialId : raw.wanted) {
            for (LocalDate dueDate : raw.dateKeys(materialId)) {
                BigDecimal po = dateQty(raw.poByDate.get(materialId), dueDate);
                BigDecimal pr = dateQty(raw.prByDate.get(materialId), dueDate);
                BigDecimal qty = po.add(pr);
                if (qty.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                PurchaseInTransitBucketView view = new PurchaseInTransitBucketView();
                view.setMaterialId(materialId);
                view.setDueDate(dueDate);
                view.setPurchaseOrderQty(po);
                view.setRequisitionQty(pr);
                view.setQty(qty);
                result.add(view);
            }
        }
        return result;
    }

    private static final int MAX_IN_TRANSIT_BUCKETS = 500;

    private static final int MAX_IN_TRANSIT_MATERIALS = 50;

    private List<Long> normalizeWanted(List<Long> materialIds) {
        return materialIds == null ? List.of() : materialIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .limit(MAX_IN_TRANSIT_MATERIALS)
                .toList();
    }

    private static BigDecimal sumByDate(Map<LocalDate, BigDecimal> byDate) {
        return byDate == null ? BigDecimal.ZERO
                : byDate.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal dateQty(Map<LocalDate, BigDecimal> byDate, LocalDate date) {
        if (byDate == null) {
            return BigDecimal.ZERO;
        }
        // HashMap 允许 null key，「无交期」就是 dueDate=null 那一桶
        return byDate.getOrDefault(date, BigDecimal.ZERO);
    }

    /**
     * 采购在途取数（M24-F 抽出）：PO 看行 {@code delivery_date}，PR 看行 {@code delivery_date}（V38 新增）。
     *
     * <p>PR 只算「尚未转单的剩余量」：部分转单（M12-F）后 {@code converted_qty > 0}，按全量计会把
     * 已转成 PO 的那部分重复算一遍（PO 差额在上面已经计过），真机曾因此把 MAT-002 的在途高估 37。
     */
    private InTransitRaw loadInTransit(List<Long> wanted) {
        InTransitRaw raw = new InTransitRaw(wanted);
        if (wanted.isEmpty()) {
            return raw;
        }

        List<Long> approvedOrderIds = purchaseOrderMapper.selectList(
                        new LambdaQueryWrapper<PurchaseOrder>().eq(PurchaseOrder::getStatus, "APPROVED")
                                .select(PurchaseOrder::getId))
                .stream().map(PurchaseOrder::getId).toList();
        if (!approvedOrderIds.isEmpty()) {
            for (PurchaseOrderItem item : purchaseOrderItemMapper.selectList(
                    new LambdaQueryWrapper<PurchaseOrderItem>()
                            .in(PurchaseOrderItem::getOrderId, approvedOrderIds)
                            .in(PurchaseOrderItem::getMaterialId, wanted)
                            .apply("quantity > COALESCE(received_qty, 0)"))) {
                BigDecimal diff = item.getQuantity()
                        .subtract(item.getReceivedQty() == null ? BigDecimal.ZERO : item.getReceivedQty());
                raw.addPo(item.getMaterialId(), item.getDeliveryDate(), diff);
                raw.orderIds.computeIfAbsent(item.getMaterialId(), k -> new HashSet<>()).add(item.getOrderId());
            }
        }

        List<Long> openRequisitionIds = requisitionMapper.selectList(
                        new LambdaQueryWrapper<PurchaseRequisition>()
                                .in(PurchaseRequisition::getStatus, List.of("SUBMITTED", "APPROVED"))
                                .select(PurchaseRequisition::getId))
                .stream().map(PurchaseRequisition::getId).toList();
        if (!openRequisitionIds.isEmpty()) {
            for (PurchaseRequisitionItem item : requisitionItemMapper.selectList(
                    new LambdaQueryWrapper<PurchaseRequisitionItem>()
                            .in(PurchaseRequisitionItem::getRequisitionId, openRequisitionIds)
                            .in(PurchaseRequisitionItem::getMaterialId, wanted))) {
                BigDecimal remaining = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
                if (item.getConvertedQty() != null) {
                    remaining = remaining.subtract(item.getConvertedQty());
                }
                if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                    raw.addPr(item.getMaterialId(), item.getDeliveryDate(), remaining);
                }
            }
        }
        return raw;
    }

    /** 在途原始数据：物料 → 到货日（null = 未指定）→ 数量，PO 与 PR 分开留，接口各自决定怎么合并 */
    private static final class InTransitRaw {

        private final List<Long> wanted;

        private final Map<Long, Map<LocalDate, BigDecimal>> poByDate = new HashMap<>();

        private final Map<Long, Map<LocalDate, BigDecimal>> prByDate = new HashMap<>();

        private final Map<Long, Set<Long>> orderIds = new HashMap<>();

        private InTransitRaw(List<Long> wanted) {
            this.wanted = wanted;
        }

        private void addPo(Long materialId, LocalDate dueDate, BigDecimal qty) {
            poByDate.computeIfAbsent(materialId, k -> new HashMap<>()).merge(dueDate, qty, BigDecimal::add);
        }

        private void addPr(Long materialId, LocalDate dueDate, BigDecimal qty) {
            prByDate.computeIfAbsent(materialId, k -> new HashMap<>()).merge(dueDate, qty, BigDecimal::add);
        }

        /** 该物料出现过的全部到货日（含 null），按日期升序、null 排最后 */
        private List<LocalDate> dateKeys(Long materialId) {
            Set<LocalDate> keys = new java.util.TreeSet<>(Comparator.nullsLast(Comparator.<LocalDate>naturalOrder()));
            Map<LocalDate, BigDecimal> po = poByDate.get(materialId);
            if (po != null) {
                keys.addAll(po.keySet());
            }
            Map<LocalDate, BigDecimal> pr = prByDate.get(materialId);
            if (pr != null) {
                keys.addAll(pr.keySet());
            }
            return new ArrayList<>(keys);
        }
    }

    private RequisitionProgressView missing(String docNo) {
        RequisitionProgressView view = new RequisitionProgressView();
        view.setDocNo(docNo);
        view.setStatus("MISSING");
        view.setClosed(false);
        view.setRequestedQty(BigDecimal.ZERO);
        view.setReceivedQty(BigDecimal.ZERO);
        return view;
    }

    private <T> Page<T> page(long pageNum, long pageSize) {
        if (pageNum < 1) throw new BusinessException(ErrorCode.PARAM_ERROR, "pageNum 必须大于 0");
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "pageSize 必须在 1-" + MAX_PAGE_SIZE + " 之间");
        }
        return new Page<>(pageNum, pageSize);
    }
}
