package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.openapi.dto.OpenPage;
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
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 开放平台只读同步查询：统一分页上限与增量更新时间过滤
 */
@Service
@RequiredArgsConstructor
public class OpenApiQueryService {

    private static final long MAX_PAGE_SIZE = 200;

    private final BaseMaterialMapper materialMapper;
    private final BaseCustomerMapper customerMapper;
    private final BaseSupplierMapper supplierMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InvStockMapper stockMapper;
    private final PurchaseOrderMapper purchaseOrderMapper;
    private final SalesOrderMapper salesOrderMapper;
    private final PurchaseRequisitionMapper requisitionMapper;
    private final PurchaseRequisitionItemMapper requisitionItemMapper;
    private final PurchaseOrderItemMapper purchaseOrderItemMapper;

    public OpenPage<BaseMaterial> materials(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseMaterial> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseMaterial::getCode, keyword)
                    .or().like(BaseMaterial::getName, keyword)
                    .or().like(BaseMaterial::getSpec, keyword));
        }
        applyTime(w, after, BaseMaterial::getUpdatedTime);
        return OpenPage.of(materialMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<BaseCustomer> customers(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseCustomer> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseCustomer::getCode, keyword)
                    .or().like(BaseCustomer::getName, keyword)
                    .or().like(BaseCustomer::getPhone, keyword));
        }
        applyTime(w, after, BaseCustomer::getUpdatedTime);
        return OpenPage.of(customerMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<BaseSupplier> suppliers(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseSupplier> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseSupplier::getCode, keyword)
                    .or().like(BaseSupplier::getName, keyword)
                    .or().like(BaseSupplier::getPhone, keyword));
        }
        applyTime(w, after, BaseSupplier::getUpdatedTime);
        return OpenPage.of(supplierMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<BaseWarehouse> warehouses(long pageNum, long pageSize, String keyword, LocalDateTime after) {
        LambdaQueryWrapper<BaseWarehouse> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            w.and(q -> q.like(BaseWarehouse::getCode, keyword).or().like(BaseWarehouse::getName, keyword));
        }
        applyTime(w, after, BaseWarehouse::getUpdatedTime);
        return OpenPage.of(warehouseMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<InvStock> stocks(long pageNum, long pageSize, Long materialId,
                                     Long warehouseId, LocalDateTime after) {
        LambdaQueryWrapper<InvStock> w = new LambdaQueryWrapper<>();
        if (materialId != null) w.eq(InvStock::getMaterialId, materialId);
        if (warehouseId != null) w.eq(InvStock::getWarehouseId, warehouseId);
        applyTime(w, after, InvStock::getUpdatedTime);
        return OpenPage.of(stockMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<PurchaseOrder> purchaseOrders(long pageNum, long pageSize, String keyword,
                                                  String status, LocalDateTime after) {
        LambdaQueryWrapper<PurchaseOrder> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) w.like(PurchaseOrder::getDocNo, keyword);
        if (StringUtils.hasText(status)) w.eq(PurchaseOrder::getStatus, status);
        applyTime(w, after, PurchaseOrder::getUpdatedTime);
        return OpenPage.of(purchaseOrderMapper.selectPage(page(pageNum, pageSize), w));
    }

    public OpenPage<SalesOrder> salesOrders(long pageNum, long pageSize, String keyword,
                                            String status, LocalDateTime after) {
        LambdaQueryWrapper<SalesOrder> w = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) w.like(SalesOrder::getDocNo, keyword);
        if (StringUtils.hasText(status)) w.eq(SalesOrder::getStatus, status);
        applyTime(w, after, SalesOrder::getUpdatedTime);
        return OpenPage.of(salesOrderMapper.selectPage(page(pageNum, pageSize), w));
    }

    private <T> void applyTime(LambdaQueryWrapper<T> w, LocalDateTime after,
                               com.baomidou.mybatisplus.core.toolkit.support.SFunction<T, ?> column) {
        if (after != null) {
            w.ge(column, after).orderByAsc(column);
        } else {
            w.orderByDesc(column);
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

        // PO 行：按 orderId 聚已入库量（material → receivedQty）
        Set<Long> orderIds = new LinkedHashSet<>();
        for (PurchaseRequisition r : requisitions) {
            if (r.getConvertedOrderId() != null) {
                orderIds.add(r.getConvertedOrderId());
            }
        }
        Map<Long, PurchaseOrder> orderById = new HashMap<>();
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

            BigDecimal received = BigDecimal.ZERO;
            if (r.getConvertedOrderId() != null) {
                PurchaseOrder order = orderById.get(r.getConvertedOrderId());
                view.setOrderNo(order == null ? r.getConvertedOrderNo() : order.getDocNo());
                view.setOrderStatus(order == null ? null : order.getStatus());
                Map<Long, BigDecimal> byMaterial =
                        receivedByOrderMaterial.getOrDefault(r.getConvertedOrderId(), Map.of());
                for (Long materialId : materials) {
                    received = received.add(byMaterial.getOrDefault(materialId, BigDecimal.ZERO));
                }
            }
            view.setReceivedQty(received);
            result.put(docNo, view);
        }
        return new ArrayList<>(result.values());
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
