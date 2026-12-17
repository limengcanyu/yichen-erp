package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.inventory.dto.SafetyQtyRequest;
import com.yichen.inventory.dto.StockAdjustRequest;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.InventoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

/**
 * 库存台账与流水
 */
@RestController
@RequestMapping("/api/v1/inventory")
@RequiredArgsConstructor
public class InventoryController {

    private final InvStockMapper stockMapper;
    private final InvTransactionMapper transactionMapper;
    private final InventoryService inventoryService;

    /** 库存台账查询 */
    @GetMapping("/stocks")
    @PreAuthorize("hasAuthority('inv:stock')")
    public Result<IPage<InvStock>> stocks(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) Long materialId,
                                          @RequestParam(required = false) Long warehouseId,
                                          @RequestParam(required = false) String stockStatus,
                                          @RequestParam(required = false) String batchNo) {
        LambdaQueryWrapper<InvStock> wrapper = new LambdaQueryWrapper<>();
        if (materialId != null) wrapper.eq(InvStock::getMaterialId, materialId);
        if (warehouseId != null) wrapper.eq(InvStock::getWarehouseId, warehouseId);
        // 批次筛选（M16）：模糊匹配，便于按「B2026」前缀捞整批
        if (StringUtils.hasText(batchNo)) wrapper.like(InvStock::getBatchNo, batchNo.trim());
        // 按库存状态筛选（M14）：默认全部；HAS_QC / HAS_BLOCKED 只看被隔离的库存
        if ("HAS_QC".equals(stockStatus)) wrapper.gt(InvStock::getQcQty, BigDecimal.ZERO);
        if ("HAS_BLOCKED".equals(stockStatus)) wrapper.gt(InvStock::getBlockedQty, BigDecimal.ZERO);
        if ("RESTRICTED".equals(stockStatus)) {
            wrapper.and(w -> w.gt(InvStock::getQcQty, BigDecimal.ZERO).or().gt(InvStock::getBlockedQty, BigDecimal.ZERO));
        }
        wrapper.orderByDesc(InvStock::getUpdatedTime);
        return Result.ok(stockMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    /** 库存预警查询：数量低于安全库存（safety_qty > 0）的台账 */
    @GetMapping("/stocks/warning")
    @PreAuthorize("hasAuthority('inv:stock')")
    public Result<IPage<InvStock>> warnings(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize,
                                            @RequestParam(required = false) Long warehouseId) {
        LambdaQueryWrapper<InvStock> wrapper = new LambdaQueryWrapper<>();
        if (warehouseId != null) wrapper.eq(InvStock::getWarehouseId, warehouseId);
        wrapper.apply("safety_qty > 0 AND quantity < safety_qty");
        wrapper.orderByDesc(InvStock::getUpdatedTime);
        return Result.ok(stockMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    /** 设置安全库存（预警线） */
    @PutMapping("/stocks/safety")
    @PreAuthorize("hasAuthority('inv:stock:safety')")
    public Result<Void> setSafety(@RequestBody SafetyQtyRequest req) {
        if (req.getMaterialId() == null || req.getWarehouseId() == null || req.getSafetyQty() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料/仓库/安全库存不能为空");
        }
        inventoryService.setSafetyQty(req.getMaterialId(), req.getWarehouseId(), req.getSafetyQty());
        return Result.ok();
    }

    /** 库存流水追溯 */
    @GetMapping("/transactions")
    @PreAuthorize("hasAuthority('inv:transaction')")
    public Result<IPage<InvTransaction>> transactions(@RequestParam(defaultValue = "1") long pageNum,
                                                      @RequestParam(defaultValue = "20") long pageSize,
                                                      @RequestParam(required = false) Long materialId,
                                                      @RequestParam(required = false) String bizType,
                                                      @RequestParam(required = false) String transType) {
        LambdaQueryWrapper<InvTransaction> wrapper = new LambdaQueryWrapper<>();
        if (materialId != null) wrapper.eq(InvTransaction::getMaterialId, materialId);
        if (StringUtils.hasText(bizType)) wrapper.eq(InvTransaction::getBizType, bizType);
        if (StringUtils.hasText(transType)) wrapper.eq(InvTransaction::getTransType, transType);
        wrapper.orderByDesc(InvTransaction::getCreatedTime);
        return Result.ok(transactionMapper.selectPage(new Page<>(pageNum, pageSize), wrapper));
    }

    /** 手动库存调整（其他出入库） */
    @PostMapping("/stocks/adjust")
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    public Result<Void> adjust(@RequestBody StockAdjustRequest req) {
        if (req.getMaterialId() == null || req.getWarehouseId() == null || req.getQuantity() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料/仓库/数量不能为空");
        }
        BigDecimal qty = req.getQuantity();
        if ("IN".equalsIgnoreCase(req.getDirection())) {
            inventoryService.increase(req.getMaterialId(), req.getWarehouseId(), qty, req.getPrice(),
                    "OTHER_IN", "MANUAL_ADJUST", null, null);
        } else if ("OUT".equalsIgnoreCase(req.getDirection())) {
            inventoryService.decrease(req.getMaterialId(), req.getWarehouseId(), qty,
                    "OTHER_OUT", "MANUAL_ADJUST", null, null);
        } else {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调整方向只能是 IN 或 OUT");
        }
        return Result.ok();
    }
}
