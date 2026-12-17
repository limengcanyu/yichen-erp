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
 *
 * <p>库存状态（M14，对标 SAP MARD）：一行台账带三个数量列——quantity 非限制、
 * qcQty 质检、blockedQty 冻结；成本单价在行上只有一份，移动加权按「三状态总量」算，
 * 质检库存同样计价，不会因为隔离而把成本丢掉。可用量只算 quantity。
 */
@Service
@RequiredArgsConstructor
public class InventoryService {

    private static final String BATCH_DEFAULT = "DEFAULT";

    /** 非限制使用库存（可用，SAP LABST） */
    public static final String STATUS_UNRESTRICTED = "UNRESTRICTED";
    /** 质检库存（SAP INSME） */
    public static final String STATUS_QC = "QC";
    /** 冻结库存（SAP SPEME） */
    public static final String STATUS_BLOCKED = "BLOCKED";

    private final InvStockMapper stockMapper;
    private final InvTransactionMapper transactionMapper;
    private final StockDailyService stockDailyService;

    /**
     * 入库：增加库存 + 重算移动加权成本 + 写流水（默认落非限制库存）
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo) {
        return increase(materialId, warehouseId, quantity, price, transType, bizType, bizId, bizNo, null, null);
    }

    /**
     * 入库重载：带质量标签（MES 完工入库回写检验结论）。
     * 质量结论既落流水标记，也决定入哪个库存状态：不合格品进质检库存（不可用），其余进非限制库存。
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo,
                               QualityTag qualityTag) {
        return increase(materialId, warehouseId, quantity, price, transType, bizType, bizId, bizNo,
                qualityTag, null);
    }

    /**
     * 入库最终实现：stockStatus 为空时按质量结论推导（UNQUALIFIED → 质检库存，其余 → 非限制库存）
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo,
                               QualityTag qualityTag, String stockStatus) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库数量必须大于 0");
        }
        String status = normalizeStatus(stockStatus != null ? stockStatus : statusOfQuality(qualityTag));
        BigDecimal costAmount = quantity.multiply(price == null ? BigDecimal.ZERO : price);
        InvStock stock = getOrCreateStock(materialId, warehouseId);

        BigDecimal oldTotal = totalQty(stock);
        BigDecimal oldCost = nz(stock.getCostPrice());
        BigDecimal newTotal = oldTotal.add(quantity);
        // 移动加权平均成本 = (原总量*原成本 + 本次入库金额) / 新总量；三状态共用一份成本
        BigDecimal newCost = newTotal.compareTo(BigDecimal.ZERO) == 0
                ? BigDecimal.ZERO
                : oldTotal.multiply(oldCost).add(costAmount)
                        .divide(newTotal, 4, RoundingMode.HALF_UP);

        setStatusQty(stock, status, statusQty(stock, status).add(quantity));
        stock.setCostPrice(newCost);
        stockMapper.updateById(stock); // @Version 乐观锁自动生效

        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                quantity, costAmount, statusQty(stock, status), qualityTag, status);
        stockDailyService.capture(LocalDate.now(), materialId);
        return stock.getQuantity();
    }

    /**
     * 出库：校验可用（非限制）库存 -> 扣减 + 写流水（成本沿用当前移动平均）
     */
    @Transactional
    public BigDecimal decrease(Long materialId, Long warehouseId, BigDecimal quantity,
                               String transType, String bizType, Long bizId, String bizNo) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库数量必须大于 0");
        }
        InvStock stock = getStock(materialId, warehouseId);
        BigDecimal qty = stock == null ? BigDecimal.ZERO : nz(stock.getQuantity());
        BigDecimal locked = stock == null ? BigDecimal.ZERO : nz(stock.getLockedQty());
        BigDecimal available = qty.subtract(locked);
        if (available.compareTo(quantity) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH, notEnoughMessage(stock, available, quantity));
        }
        BigDecimal newQty = qty.subtract(quantity);
        stock.setQuantity(newQty);
        stockMapper.updateById(stock);

        BigDecimal cost = stock.getCostPrice() == null ? BigDecimal.ZERO : stock.getCostPrice();
        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                quantity.negate(), quantity.multiply(cost), newQty, null, STATUS_UNRESTRICTED);
        stockDailyService.capture(LocalDate.now(), materialId);
        return newQty;
    }

    /**
     * 库存状态转移（非限制 / 质检 / 冻结之间搬数量，成本单价不变）。
     * 用一条条件更新同时完成「源状态扣减 + 目标状态增加」，源状态数量不足时更新 0 行。
     *
     * @return 目标状态转移后的数量
     */
    @Transactional
    public BigDecimal transferStatus(Long materialId, Long warehouseId, BigDecimal quantity,
                                     String fromStatus, String toStatus, String transType,
                                     String bizType, Long bizId, String bizNo) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "转移数量必须大于 0");
        }
        String from = normalizeStatus(fromStatus);
        String to = normalizeStatus(toStatus);
        if (from.equals(to)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "源状态与目标状态不能相同");
        }
        String fromCol = columnOf(from);
        String toCol = columnOf(to);

        int updated = stockMapper.moveStatusQty(materialId, warehouseId, BATCH_DEFAULT, fromCol, toCol, quantity);
        if (updated == 0) {
            InvStock current = getStock(materialId, warehouseId);
            BigDecimal now = current == null ? BigDecimal.ZERO : statusQty(current, from);
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    statusLabel(from) + "不足：现有 " + now.stripTrailingZeros().toPlainString()
                            + "，需要 " + quantity.stripTrailingZeros().toPlainString());
        }
        InvStock stock = getStock(materialId, warehouseId);
        BigDecimal cost = stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice());
        BigDecimal costAmount = quantity.multiply(cost);
        // 两条镜像流水：源状态出、目标状态入，余额各记「变动后该状态的数量」
        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                quantity.negate(), costAmount, statusQty(stock, from), null, from);
        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                quantity, costAmount, statusQty(stock, to), null, to);
        stockDailyService.capture(LocalDate.now(), materialId);
        return statusQty(stock, to);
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
     * 账实修正（盘点等）：diffQty 可正可负，直接修正台账数量（非限制库存）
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
        BigDecimal oldQty = nz(stock.getQuantity());
        BigDecimal newQty = oldQty.add(diffQty);
        if (newQty.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    "修正后库存不能为负：当前 " + oldQty.toPlainString() + "，修正 " + diffQty.toPlainString());
        }
        BigDecimal oldCost = nz(stock.getCostPrice());
        if (diffQty.compareTo(BigDecimal.ZERO) > 0) {
            // 盘盈：按盘点快照单价重算移动加权成本（分母用三状态总量）
            BigDecimal oldTotal = totalQty(stock);
            BigDecimal newTotal = oldTotal.add(diffQty);
            BigDecimal costAmount = diffQty.multiply(price == null ? BigDecimal.ZERO : price);
            BigDecimal newCost = newTotal.compareTo(BigDecimal.ZERO) == 0
                    ? BigDecimal.ZERO
                    : oldTotal.multiply(oldCost).add(costAmount).divide(newTotal, 4, RoundingMode.HALF_UP);
            stock.setCostPrice(newCost);
        }
        stock.setQuantity(newQty);
        stockMapper.updateById(stock); // @Version 乐观锁自动生效

        writeTransaction(materialId, warehouseId, transType, bizType, bizId, bizNo,
                diffQty, diffQty.abs().multiply(price == null ? oldCost : price), newQty, null,
                STATUS_UNRESTRICTED);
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

    /** 质量结论 → 库存状态：只有明确不合格才隔离，未检验/合格/让步都按可用处理（不改变既有行为） */
    public static String statusOfQuality(QualityTag tag) {
        if (tag != null && "UNQUALIFIED".equals(tag.getStatus())) {
            return STATUS_QC;
        }
        return STATUS_UNRESTRICTED;
    }

    public static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return STATUS_UNRESTRICTED;
        }
        String s = status.trim().toUpperCase();
        if (!STATUS_UNRESTRICTED.equals(s) && !STATUS_QC.equals(s) && !STATUS_BLOCKED.equals(s)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "未知的库存状态：" + status);
        }
        return s;
    }

    public static String statusLabel(String status) {
        return switch (normalizeStatus(status)) {
            case STATUS_QC -> "质检库存";
            case STATUS_BLOCKED -> "冻结库存";
            default -> "非限制库存";
        };
    }

    /** 状态 → 台账列名（白名单，绝不接受外部传入的列名） */
    private static String columnOf(String status) {
        return switch (normalizeStatus(status)) {
            case STATUS_QC -> "qc_qty";
            case STATUS_BLOCKED -> "blocked_qty";
            default -> "quantity";
        };
    }

    /** 取台账某个库存状态的数量；public 供开放平台（不同包）判断放行方向用 */
    public static BigDecimal statusQty(InvStock stock, String status) {
        return switch (normalizeStatus(status)) {
            case STATUS_QC -> nz(stock.getQcQty());
            case STATUS_BLOCKED -> nz(stock.getBlockedQty());
            default -> nz(stock.getQuantity());
        };
    }

    private static void setStatusQty(InvStock stock, String status, BigDecimal value) {
        switch (normalizeStatus(status)) {
            case STATUS_QC -> stock.setQcQty(value);
            case STATUS_BLOCKED -> stock.setBlockedQty(value);
            default -> stock.setQuantity(value);
        }
    }

    /** 三状态数量合计（成本口径的分母） */
    static BigDecimal totalQty(InvStock stock) {
        return nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
    }

    /** 库存不足时把「被隔离的库存」也报出来，否则用户不知道为什么明明有货却出不了 */
    private static String notEnoughMessage(InvStock stock, BigDecimal available, BigDecimal need) {
        StringBuilder sb = new StringBuilder("库存不足：可用 ").append(available.stripTrailingZeros().toPlainString())
                .append("，需要 ").append(need.stripTrailingZeros().toPlainString());
        BigDecimal qc = stock == null ? BigDecimal.ZERO : nz(stock.getQcQty());
        BigDecimal blocked = stock == null ? BigDecimal.ZERO : nz(stock.getBlockedQty());
        if (qc.compareTo(BigDecimal.ZERO) > 0 || blocked.compareTo(BigDecimal.ZERO) > 0) {
            sb.append("（另有质检库存 ").append(qc.stripTrailingZeros().toPlainString())
                    .append("、冻结库存 ").append(blocked.stripTrailingZeros().toPlainString())
                    .append(" 不可用，需先做库存状态转移）");
        }
        return sb.toString();
    }

    private InvStock getOrCreateStock(Long materialId, Long warehouseId) {
        InvStock stock = getStock(materialId, warehouseId);
        if (stock == null) {
            stock = new InvStock();
            stock.setMaterialId(materialId);
            stock.setWarehouseId(warehouseId);
            stock.setBatchNo(BATCH_DEFAULT);
            stock.setQuantity(BigDecimal.ZERO);
            stock.setQcQty(BigDecimal.ZERO);
            stock.setBlockedQty(BigDecimal.ZERO);
            stock.setLockedQty(BigDecimal.ZERO);
            stock.setCostPrice(BigDecimal.ZERO);
            stockMapper.insert(stock);
        }
        return stock;
    }

    private void writeTransaction(Long materialId, Long warehouseId, String transType, String bizType,
                                  Long bizId, String bizNo, BigDecimal quantity, BigDecimal costAmount,
                                  BigDecimal balanceQty, QualityTag qualityTag, String stockStatus) {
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
        tx.setStockStatus(stockStatus == null ? STATUS_UNRESTRICTED : stockStatus);
        if (!QualityTag.isEmpty(qualityTag)) {
            tx.setQualityStatus(qualityTag.getStatus());
            tx.setInspectionNo(qualityTag.getInspectionNo());
        }
        tx.setTransTime(LocalDateTime.now());
        transactionMapper.insert(tx);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
