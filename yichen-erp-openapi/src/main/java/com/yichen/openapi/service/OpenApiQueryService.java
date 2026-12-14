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
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.mapper.SalesOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;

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

    private <T> Page<T> page(long pageNum, long pageSize) {
        if (pageNum < 1) throw new BusinessException(ErrorCode.PARAM_ERROR, "pageNum 必须大于 0");
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "pageSize 必须在 1-" + MAX_PAGE_SIZE + " 之间");
        }
        return new Page<>(pageNum, pageSize);
    }
}
