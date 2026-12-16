package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;

/**
 * 库存核心服务：台账增减 + 移动加权成本 + 流水留痕
 * 由采购入库、销售出库等模块调用，所有变动必须在事务内
 */
@Service
@RequiredArgsConstructor
public class InventoryService {

    private static final String BATCH_DEFAULT = "DEFAULT";

    private final InvStockMapper stockMapper;
    private final InvTransactionMapper transactionMapper;
    private final StockDailyService stockDailyService;

    /**
     * 入库：增加库存 + 重算移动加权成本 + 写流水
     *
     * @param materialId 物料
     * @param warehouseId 仓库
     * @param quantity 入库数量（正数）
     * @param price 入库单价（用于成本计算）
     * @param transType 流水类型 PUR_IN 等
     * @param bizType 来源单据类型
     * @param bizId 来源单据 ID
     * @param bizNo 来源单据号
     * @return 变动后结存数量
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo) {
        return increase(materialId, warehouseId, quantity, price, transType, bizType, bizId, bizNo, null);
    }

    /**
     * 入库重载：带质量标签（MES 完工入库回写检验结论）。
     * 质量结论只落流水标记，不改变数量与成本计算。
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo,
                               QualityTag qualityTag) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库数量必须大于 0");
        }
        BigDecimal costAmount = quantity.multiply(price == null ? BigDecimal.ZERO : price);
        InvStock stock = getOrCreateStock(materialId, warehouseId);

        BigDecimal oldQty = stock.getQuantity() == null ? BigDecimal.ZERO : stock.getQuantity();
        BigDecimal oldCost = stock.getCostPrice() == null ? BigDecimal.ZERO : stock.getCostPrice();
        BigDecimal newQty = oldQty.add(quantity);
        // 移动加权平均成本 = (原数量*原成本 + 本次入库金额) / 新数量
        BigDecimal newCost = newQty.compareTo(BigDecimal.ZERO) == 0
                ? BigDecimal.ZERO
                : oldQty.multiply(oldCost).add(costAmount)
                        .divide(newQty, 4, RoundingMode.HALF_UP);

        stock.setQuantity(newQty);
        stock.setCostPrice(newCost);
        stockMapper.updateById(stock); // @Version 乐观锁自动生效

        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                quantity, costAmount, newQty, qualityTag);
        stockDailyService.capture(LocalDate.now(), materialId);
        return newQty;
    }

    /**
     * 出库：校验可用库存 -> 扣减 + 写流水（成本沿用当前移动平均）
     */
    @Transactional
    public BigDecimal decrease(Long materialId, Long warehouseId, BigDecimal quantity,
                               String transType, String bizType, Long bizId, String bizNo) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库数量必须大于 0");
        }
        InvStock stock = getStock(materialId, warehouseId);
        BigDecimal qty = stock == null ? BigDecimal.ZERO : stock.getQuantity();
        BigDecimal locked = stock == null || stock.getLockedQty() == null ? BigDecimal.ZERO : stock.getLockedQty();
        if (qty.subtract(locked).compareTo(quantity) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    "库存不足：可用 " + qty.subtract(locked).toPlainString() + "，需要 " + quantity.toPlainString());
        }
        BigDecimal newQty = qty.subtract(quantity);
        stock.setQuantity(newQty);
        stockMapper.updateById(stock);

        BigDecimal cost = stock.getCostPrice() == null ? BigDecimal.ZERO : stock.getCostPrice();
        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                quantity.negate(), quantity.multiply(cost), newQty, null);
        stockDailyService.capture(LocalDate.now(), materialId);
        return newQty;
    }

    /**
     * 按业务单号反查出库单价（退料/红冲按原发料成本回冲）。
     * 单价由流水还原：出库行 cost_amount 与 quantity 同为负数，商即单价。
     *
     * @return 找不到返回 null —— 历史数据缺流水时退料不能让整笔业务失败
     */
    public BigDecimal findOutboundUnitCost(String bizNo, Long materialId, Long warehouseId) {
        if (bizNo == null || materialId == null) {
            return null;
        }
        LambdaQueryWrapper<InvTransaction> query = new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizNo, bizNo)
                .eq(InvTransaction::getMaterialId, materialId)
                .lt(InvTransaction::getQuantity, BigDecimal.ZERO)
                .orderByDesc(InvTransaction::getId)
                .last("LIMIT 1");
        if (warehouseId != null) {
            query.eq(InvTransaction::getWarehouseId, warehouseId);
        }
        InvTransaction tx = transactionMapper.selectOne(query);
        if (tx == null || tx.getQuantity() == null || tx.getQuantity().compareTo(BigDecimal.ZERO) == 0) {
            return null;
        }
        // 出库流水的数量为负、成本金额按正数记（writeTransaction 里 cost 不取负），所以两边都取绝对值
        BigDecimal costAmount = tx.getCostAmount() == null ? BigDecimal.ZERO : tx.getCostAmount().abs();
        return costAmount.divide(tx.getQuantity().abs(), 4, RoundingMode.HALF_UP);
    }

    /**
     * 账实修正（盘点等）：diffQty 可正可负，直接修正台账数量
     * 盘盈按给定单价重算移动加权成本；盘亏按当前成本出账
     * 与 decrease 不同：不受锁定数量限制（锁定仅是业务占用语义，账面本身就要修正）
     */
    @Transactional
    public BigDecimal adjustQty(Long materialId, Long warehouseId, BigDecimal diffQty, BigDecimal price,
                                String transType, String bizType, Long bizId, String bizNo) {
        if (diffQty == null || diffQty.compareTo(BigDecimal.ZERO) == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "修正数量不能为 0");
        }
        InvStock stock = getOrCreateStock(materialId, warehouseId);
        BigDecimal oldQty = stock.getQuantity() == null ? BigDecimal.ZERO : stock.getQuantity();
        BigDecimal newQty = oldQty.add(diffQty);
        if (newQty.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    "修正后库存不能为负：当前 " + oldQty.toPlainString() + "，修正 " + diffQty.toPlainString());
        }
        BigDecimal oldCost = stock.getCostPrice() == null ? BigDecimal.ZERO : stock.getCostPrice();
        if (diffQty.compareTo(BigDecimal.ZERO) > 0) {
            // 盘盈：按盘点快照单价重算移动加权成本
            BigDecimal costAmount = diffQty.multiply(price == null ? BigDecimal.ZERO : price);
            BigDecimal newCost = oldQty.multiply(oldCost).add(costAmount)
                    .divide(newQty, 4, RoundingMode.HALF_UP);
            stock.setCostPrice(newCost);
        }
        stock.setQuantity(newQty);
        stockMapper.updateById(stock); // @Version 乐观锁自动生效

        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                diffQty, diffQty.abs().multiply(price == null ? oldCost : price), newQty, null);
        stockDailyService.capture(LocalDate.now(), materialId);
        return newQty;
    }

    /**
     * 设置安全库存（预警线）：台账不存在时自动创建空台账
     */
    @Transactional
    public void setSafetyQty(Long materialId, Long warehouseId, BigDecimal safetyQty) {
        if (safetyQty == null || safetyQty.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "安全库存不能为负数");
        }
        InvStock stock = getOrCreateStock(materialId, warehouseId);
        stock.setSafetyQty(safetyQty);
        stockMapper.updateById(stock);
    }

    /**
     * 查询某业务单据、某物料最近一次出库流水的成本金额（供销售出库自动记账结转成本）
     */
    public BigDecimal lastOutCostAmount(Long bizId, String bizType, Long materialId, String transType) {
        InvTransaction tx = transactionMapper.selectOne(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizId, bizId)
                .eq(InvTransaction::getBizType, bizType)
                .eq(InvTransaction::getMaterialId, materialId)
                .eq(InvTransaction::getTransType, transType)
                .orderByDesc(InvTransaction::getCreatedTime)
                .orderByDesc(InvTransaction::getId)
                .last("LIMIT 1"));
        return tx == null || tx.getCostAmount() == null ? BigDecimal.ZERO : tx.getCostAmount();
    }

    public InvStock getStock(Long materialId, Long warehouseId) {
        return stockMapper.selectOne(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .eq(InvStock::getBatchNo, BATCH_DEFAULT)
                .last("LIMIT 1"));
    }

    private InvStock getOrCreateStock(Long materialId, Long warehouseId) {
        InvStock stock = getStock(materialId, warehouseId);
        if (stock == null) {
            stock = new InvStock();
            stock.setMaterialId(materialId);
            stock.setWarehouseId(warehouseId);
            stock.setBatchNo(BATCH_DEFAULT);
            stock.setQuantity(BigDecimal.ZERO);
            stock.setLockedQty(BigDecimal.ZERO);
            stock.setCostPrice(BigDecimal.ZERO);
            stockMapper.insert(stock);
        }
        return stock;
    }

    private void writeTransaction(Long materialId, Long warehouseId, String transType, String bizType,
                                  Long bizId, String bizNo, BigDecimal quantity, BigDecimal costAmount,
                                  BigDecimal balanceQty, QualityTag qualityTag) {
        InvTransaction tx = new InvTransaction();
        tx.setMaterialId(materialId);
        tx.setWarehouseId(warehouseId);
        tx.setBatchNo(BATCH_DEFAULT);
        tx.setTransType(transType);
        tx.setBizType(bizType);
        tx.setBizId(bizId);
        tx.setBizNo(bizNo);
        tx.setQuantity(quantity);
        tx.setCostAmount(costAmount);
        tx.setBalanceQty(balanceQty);
        if (!QualityTag.isEmpty(qualityTag)) {
            tx.setQualityStatus(qualityTag.getStatus());
            tx.setInspectionNo(qualityTag.getInspectionNo());
        }
        tx.setTransTime(LocalDateTime.now());
        transactionMapper.insert(tx);
    }
}
