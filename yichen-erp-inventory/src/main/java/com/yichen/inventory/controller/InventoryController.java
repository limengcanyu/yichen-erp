package com.yichen.inventory.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.common.spi.StockAdjustVoucherPort;
import com.yichen.common.util.SerialNos;
import com.yichen.inventory.dto.SafetyQtyRequest;
import com.yichen.inventory.dto.StockAdjustRequest;
import com.yichen.inventory.dto.StockOpeningRequest;
import com.yichen.inventory.dto.StockOpeningView;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.InventoryService;
import com.yichen.inventory.service.StockOpeningService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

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
    private final StockOpeningService stockOpeningService;
    /** 库存修正记账（M42）：finance 未装时降级为只改库存，不启动失败 */
    private final ObjectProvider<StockAdjustVoucherPort> adjustVoucherPort;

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

    /**
     * 库存期初单（M54）：读。
     *
     * <p>期初是账套的水平线，任何角色都该能看；写入另开 {@code inv:opening:write}。
     */
    @GetMapping("/stocks/opening")
    @PreAuthorize("hasAuthority('inv:opening')")
    public Result<StockOpeningView> stockOpening() {
        return Result.ok(stockOpeningService.view());
    }

    /**
     * 库存期初单（M54）：全量重建。
     *
     * <p>不出凭证——期初库存的对方科目只能由用户在期初凭证里决定（设计 D2）；
     * 期初日之后已有业务流水时拒绝重建（D7），否则反向扣减会造出负库存。
     */
    @PostMapping("/stocks/opening")
    @PreAuthorize("hasAuthority('inv:opening:write')")
    public Result<StockOpeningView> saveStockOpening(@RequestBody StockOpeningRequest req) {
        return Result.ok(stockOpeningService.save(req));
    }

    /**
     * 手动库存调整（其他出入库）。
     *
     * <p>M42 起同事务记账：增 → 借 1405 / 贷 6602，减 → 借 6602 / 贷 1405。
     * 幂等键用<b>刚写入的流水 id</b>（{@code MANUAL_ADJUST} 没有业务单据，
     * 一笔修正恰好一条流水，见 {@code docs/stock-adjust-voucher-design.md} §5.3）。
     */
    @PostMapping("/stocks/adjust")
    @PreAuthorize("hasAuthority('inv:stock:adjust')")
    @Transactional
    public Result<Void> adjust(@RequestBody StockAdjustRequest req) {
        if (req.getMaterialId() == null || req.getWarehouseId() == null || req.getQuantity() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料/仓库/数量不能为空");
        }
        BigDecimal qty = req.getQuantity();
        boolean in = "IN".equalsIgnoreCase(req.getDirection());
        if (!in && !"OUT".equalsIgnoreCase(req.getDirection())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调整方向只能是 IN 或 OUT");
        }
        // 序列号物料（M65）：逐件一行流水（一件一桶），金额汇总后记一张凭证，幂等键取首条流水
        List<String> serialNos = SerialNos.parse(req.getSerialNos());
        if (!serialNos.isEmpty()) {
            if (qty.compareTo(BigDecimal.valueOf(serialNos.size())) != 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "数量 " + qty.stripTrailingZeros().toPlainString() + " 与序列号个数 "
                                + serialNos.size() + " 不一致");
            }
            InvTransaction first = null;
            BigDecimal totalCost = BigDecimal.ZERO;
            for (String serialNo : serialNos) {
                InvTransaction one = in
                        ? inventoryService.increaseTx(req.getMaterialId(), req.getWarehouseId(), serialNo,
                                BigDecimal.ONE, req.getPrice(), "OTHER_IN", "MANUAL_ADJUST", null, null)
                        : inventoryService.decreaseTx(req.getMaterialId(), req.getWarehouseId(), serialNo,
                                BigDecimal.ONE, "OTHER_OUT", "MANUAL_ADJUST", null, null);
                if (first == null) {
                    first = one;
                }
                totalCost = totalCost.add(one.getCostAmount() == null ? BigDecimal.ZERO : one.getCostAmount());
            }
            postManualAdjustVoucher(first, totalCost, in);
            return Result.ok();
        }
        // 非序列号物料保持既有口径：入库落 DEFAULT 桶，出库按 FIFO 跨批分配（不因 M65 改变行为）
        InvTransaction flow = in
                ? inventoryService.increaseTx(req.getMaterialId(), req.getWarehouseId(), qty,
                        req.getPrice(), "OTHER_IN", "MANUAL_ADJUST", null, null)
                : inventoryService.decreaseTx(req.getMaterialId(), req.getWarehouseId(), qty,
                        "OTHER_OUT", "MANUAL_ADJUST", null, null);
        postManualAdjustVoucher(flow, flow.getCostAmount(), in);
        return Result.ok();
    }

    /** 手工修正记账：金额取流水 cost_amount（正数），方向只由 increase 决定（M42 C7） */
    private void postManualAdjustVoucher(InvTransaction flow, BigDecimal amount, boolean increase) {
        if (flow == null) {
            return;
        }
        final BigDecimal total = amount == null ? BigDecimal.ZERO : amount;
        if (total.signum() == 0) {
            return;
        }
        adjustVoucherPort.ifAvailable(port -> port.postAdjust(new StockAdjustVoucherPort.StockAdjustVoucher(
                "MANUAL_ADJUST", flow.getId(), null, LocalDate.now(),
                total.abs(), increase, increase ? "库存修正增" : "库存修正减")));
    }
}
