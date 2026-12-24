package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseBatch;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.service.BatchService;
import com.yichen.base.service.SerialService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.util.SerialNos;
import com.yichen.inventory.dto.BatchInfo;
import com.yichen.inventory.dto.CostAdjustResult;
import com.yichen.inventory.dto.IssueResult;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    /** 未指定批次的默认桶（M16）：不是「没启用批次」，而是「这批货没记批次」 */
    public static final String BATCH_DEFAULT = "DEFAULT";
    /** 批次号长度上限（M16）：库表 VARCHAR(64) */
    public static final int BATCH_MAX_LENGTH = 64;

    /** 出库分配策略（M16-C）：FIFO 按建账顺序，FEFO 按效期先到期先出 */
    public static final String STRATEGY_FIFO = "FIFO";
    public static final String STRATEGY_FEFO = "FEFO";

    /** 非限制使用库存（可用，SAP LABST） */
    public static final String STATUS_UNRESTRICTED = "UNRESTRICTED";
    /** 质检库存（SAP INSME） */
    public static final String STATUS_QC = "QC";
    /** 冻结库存（SAP SPEME） */
    public static final String STATUS_BLOCKED = "BLOCKED";

    private final InvStockMapper stockMapper;
    private final InvTransactionMapper transactionMapper;
    private final StockDailyService stockDailyService;
    private final BatchService batchService;
    private final SerialService serialService;
    private final BaseMaterialMapper baseMaterialMapper;

    /**
     * 某业务单据（出库方向）实际动到的批次与成本（M44 销售退货用）。
     *
     * <p>销售出库一次跨多批时，{@code sales_delivery_item.batch_no} 只是拼接串，
     * 退货要把数量按比例摊回<b>原批次</b>，否则会造出一个不存在的批次号（设计 §5⑤-a）。
     * 只读，不改任何台账。</p>
     */
    public List<com.yichen.inventory.dto.BatchOutflow> outboundBatches(String bizType, Long bizId, Long materialId) {
        return transactionMapper.selectOutboundBatches(bizType, bizId, materialId);
    }

    /**
     * 入库：增加库存 + 重算移动加权成本 + 写流水（默认落非限制库存）
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo) {
        return increase(materialId, warehouseId, quantity, price, transType, bizType, bizId, bizNo, null, null);
    }

    /** 入库并返回流水（M42，默认批次；手工库存修正记账用） */
    @Transactional
    public InvTransaction increaseTx(Long materialId, Long warehouseId, BigDecimal quantity, BigDecimal price,
                                     String transType, String bizType, Long bizId, String bizNo) {
        return increaseTx(materialId, warehouseId, BATCH_DEFAULT, quantity, price, transType, bizType, bizId, bizNo);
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
        return increase(materialId, warehouseId, BATCH_DEFAULT, quantity, price, transType, bizType, bizId, bizNo,
                qualityTag, stockStatus);
    }

    /** 入库（带批次、无质量标签）——调拨转入等内部场景走这里 */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo) {
        return increase(materialId, warehouseId, batchNo, quantity, price, transType, bizType, bizId, bizNo,
                null, null);
    }

    /**
     * 入库（带完整批次信息，M16-C）：入库时按需补建批次档案（只补空缺，不覆盖人工维护的日期），
     * 再落台账。采购入库 / 开放平台入库带效期时走这里，FEFO 才有数据可用。
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BatchInfo batch, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo) {
        return increase(materialId, warehouseId, batch, quantity, price, transType, bizType, bizId, bizNo, null, null);
    }

    /** 入库（带完整批次信息 + 质量结论/库存状态）：MES 完工入库走这里，建档与质量隔离两不误 */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, BatchInfo batch, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo,
                               QualityTag qualityTag, String stockStatus) {
        // 序列号物料不建批次档案：序列号是「一件一桶」，不是一批（M65）
        if (batch != null && batch.getBatchNo() != null && !batch.getBatchNo().isBlank()
                && !serialService.isSerialManaged(materialId)) {
            batchService.ensureBatch(materialId, batch.getBatchNo(), batch.getSupplierBatchNo(),
                    batch.getProductionDate(), batch.getExpiryDate(), batch.getShelfLifeDays(),
                    sourceTypeOf(transType), bizNo);
        }
        String batchNo = batch == null ? BATCH_DEFAULT : batch.getBatchNo();
        return increase(materialId, warehouseId, batchNo, quantity, price, transType, bizType, bizId, bizNo,
                qualityTag, stockStatus);
    }

    /**
     * 入库（带批次，M16）：批次为空落 DEFAULT 桶。成本按「该批次的三状态总量」重算移动加权，
     * 所以同一物料不同批次各自一份成本（同物料两批采购价不同时，出库按批次取对应成本）。
     */
    @Transactional
    public BigDecimal increase(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity, BigDecimal price,
                               String transType, String bizType, Long bizId, String bizNo,
                               QualityTag qualityTag, String stockStatus) {
        return doIncrease(materialId, warehouseId, batchNo, quantity, price, transType, bizType, bizId, bizNo,
                qualityTag, stockStatus).balanceQty();
    }

    /**
     * 入库并返回写入的流水（M42）：盘点/库存修正记账需要流水 id 当幂等键。
     * <p>其余语义与 {@link #increase} 完全一致——它自己就委托给 {@link #doIncrease}，
     * 所以「返回结存数量」与「返回流水」两条路径不会走岔。
     */
    @Transactional
    public InvTransaction increaseTx(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                                     BigDecimal price, String transType, String bizType, Long bizId, String bizNo) {
        return doIncrease(materialId, warehouseId, batchNo, quantity, price, transType, bizType, bizId, bizNo,
                null, null).flow();
    }

    /** 入库最终实现：返回「最新结存数量 + 写入的流水」，两条出口各取所需 */
    private IncreaseOutcome doIncrease(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                                       BigDecimal price, String transType, String bizType, Long bizId, String bizNo,
                                       QualityTag qualityTag, String stockStatus) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库数量必须大于 0");
        }
        String batch = normalizeBatch(batchNo);
        assertSerialInbound(materialId, batch, quantity);
        String status = normalizeStatus(stockStatus != null ? stockStatus : statusOfQuality(qualityTag));
        BigDecimal costAmount = quantity.multiply(price == null ? BigDecimal.ZERO : price);
        InvStock stock = getOrCreateStock(materialId, warehouseId, batch);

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

        InvTransaction flow = writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
                quantity, costAmount, statusQty(stock, status), qualityTag, status);
        stockDailyService.capture(LocalDate.now(), materialId);
        // 序列号物料：首次出现即建档（与批次 ensureBatch 同范式，D6）
        if (serialService.isSerialManaged(materialId)) {
            serialService.ensure(materialId, batch, serialSourceOf(transType), bizNo);
        }
        return new IncreaseOutcome(stock.getQuantity(), flow);
    }

    /** 入库结果：结存数量给老调用方，流水给需要幂等键的记账场景（M42） */
    private record IncreaseOutcome(BigDecimal balanceQty, InvTransaction flow) {
    }

    /**
     * 出库：校验可用（非限制）库存 -> 扣减 + 写流水（成本沿用当前移动平均）
     */
    @Transactional
    public BigDecimal decrease(Long materialId, Long warehouseId, BigDecimal quantity,
                               String transType, String bizType, Long bizId, String bizNo) {
        return decrease(materialId, warehouseId, BATCH_DEFAULT, quantity, transType, bizType, bizId, bizNo);
    }

    /** 出库并返回流水（M42，默认批次；手工库存修正记账用） */
    @Transactional
    public InvTransaction decreaseTx(Long materialId, Long warehouseId, BigDecimal quantity,
                                     String transType, String bizType, Long bizId, String bizNo) {
        return decreaseTx(materialId, warehouseId, BATCH_DEFAULT, quantity, transType, bizType, bizId, bizNo);
    }

    /**
     * 出库（带批次，M16）：批次为空按 DEFAULT 桶扣。DEFAULT 不足但其它批次有量时，
     * 报错要点名可用批次——不能只报「库存不足」让用户无从下手。
     */
    @Transactional
    public BigDecimal decrease(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                               String transType, String bizType, Long bizId, String bizNo) {
        return doDecrease(materialId, warehouseId, batchNo, quantity, transType, bizType, bizId, bizNo)
                .balanceQty();
    }

    /** 出库并返回写入的流水（M42：库存修正减记账要流水 id 当幂等键），语义同 {@link #decrease} */
    @Transactional
    public InvTransaction decreaseTx(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                                     String transType, String bizType, Long bizId, String bizNo) {
        return doDecrease(materialId, warehouseId, batchNo, quantity, transType, bizType, bizId, bizNo).flow();
    }

    /**
     * 按指定单价出库（M43 采购退货：必须按<b>原入库价</b>回冲，而不是当前结存均价）。
     *
     * <p>为什么不能复用 {@link #decrease}：它按结存均价计价，而退货的对方科目金额必须是
     * 「原价 × 数量」——应付要按原采购价冲减，凭证两条腿必须等额，用均价会让 2202 与台账对不上。</p>
     *
     * <p>结存单价重算：{@code (原三状态总量 × 原均价 − 出库数量 × 指定单价) / 新总量}，
     * 这就是「按原价退货让剩余库存均价漂移」的实现，**不做成本修正**（设计 §5-Q8）；
     * 退回后总量为 0 时单价归 0，避免留一个除不尽的残值。</p>
     */
    @Transactional
    public InvTransaction decreaseAtCost(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                                         BigDecimal unitCost, String transType, String bizType,
                                         Long bizId, String bizNo) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库数量必须大于 0");
        }
        BigDecimal unit = unitCost == null ? BigDecimal.ZERO : unitCost;
        String batch = normalizeBatch(batchNo);
        assertSerialOutbound(materialId, batch, transType);
        InvStock stock = getStock(materialId, warehouseId, batch);
        BigDecimal qty = stock == null ? BigDecimal.ZERO : nz(stock.getQuantity());
        BigDecimal available = qty.subtract(stock == null ? BigDecimal.ZERO : nz(stock.getLockedQty()));
        if (available.compareTo(quantity) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    notEnoughMessage(stock, available, quantity) + batchHint(materialId, warehouseId, batch));
        }
        BigDecimal oldTotal = stock == null ? BigDecimal.ZERO : totalQty(stock);
        BigDecimal oldCost = stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice());
        BigDecimal newTotal = oldTotal.subtract(quantity);
        BigDecimal costAmount = quantity.multiply(unit).setScale(4, RoundingMode.HALF_UP);
        BigDecimal newCost = newTotal.signum() <= 0 ? BigDecimal.ZERO
                : oldTotal.multiply(oldCost).subtract(costAmount)
                        .divide(newTotal, 4, RoundingMode.HALF_UP);
        BigDecimal newQty = qty.subtract(quantity);
        stock.setQuantity(newQty);
        stock.setCostPrice(newCost);
        stockMapper.updateById(stock); // @Version 乐观锁：并发下更新 0 行会抛异常整单回滚

        InvTransaction flow = writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
                quantity.negate(), costAmount, newQty, null, STATUS_UNRESTRICTED);
        stockDailyService.capture(LocalDate.now(), materialId);
        return flow;
    }

    /** 出库最终实现：返回「最新结存数量 + 写入的流水」 */
    private DecreaseOutcome doDecrease(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                                       String transType, String bizType, Long bizId, String bizNo) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库数量必须大于 0");
        }
        String batch = normalizeBatch(batchNo);
        assertSerialOutbound(materialId, batch, transType);
        InvStock stock = getStock(materialId, warehouseId, batch);
        BigDecimal qty = stock == null ? BigDecimal.ZERO : nz(stock.getQuantity());
        BigDecimal locked = stock == null ? BigDecimal.ZERO : nz(stock.getLockedQty());
        BigDecimal available = qty.subtract(locked);
        if (available.compareTo(quantity) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    notEnoughMessage(stock, available, quantity)
                            + batchHint(materialId, warehouseId, batch));
        }
        BigDecimal newQty = qty.subtract(quantity);
        stock.setQuantity(newQty);
        stockMapper.updateById(stock);

        BigDecimal cost = stock.getCostPrice() == null ? BigDecimal.ZERO : stock.getCostPrice();
        InvTransaction flow = writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
                quantity.negate(), quantity.multiply(cost), newQty, null, STATUS_UNRESTRICTED);
        stockDailyService.capture(LocalDate.now(), materialId);
        return new DecreaseOutcome(newQty, flow);
    }

    /** 出库结果：结存数量给老调用方，流水给需要幂等键的记账场景（M42） */
    private record DecreaseOutcome(BigDecimal balanceQty, InvTransaction flow) {
    }

    /**
     * 出库（M16-B，带自动分配）：指定批次只扣该批；未指定时按「DEFAULT 优先 → 建账时间最早 → id」
     * 跨批分配，每批各写一条流水、各按本批成本计价。
     *
     * <p>为什么不用纯 FIFO：M16-A 之前所有库存都在 DEFAULT 桶，先扣它才符合「老库存先出」；
     * 也不做 FEFO——效期字段 M16-C 才加，现在没有排序依据。
     */
    @Transactional
    public IssueResult issue(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                             String transType, String bizType, Long bizId, String bizNo) {
        return issue(materialId, warehouseId, batchNo, quantity, transType, bizType, bizId, bizNo, STRATEGY_FIFO);
    }

    /**
     * 出库（M16-C）：可指定分配策略。FEFO 仅影响「未指定批次」时的选择顺序；
     * 显式指定批次时先做可用性守卫（冻结/过期一律拒绝）。
     */
    @Transactional
    public IssueResult issue(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                             String transType, String bizType, Long bizId, String bizNo, String strategy) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "出库数量必须大于 0");
        }
        assertSerialOutbound(materialId, batchNo == null || batchNo.isBlank()
                ? BATCH_DEFAULT : normalizeBatch(batchNo), transType);
        IssueResult result = new IssueResult();
        if (batchNo != null && !batchNo.isBlank()) {
            // 指定批次：单批扣减，不足直接报 30001（文案带该批余量）
            String batch = normalizeBatch(batchNo);
            assertBatchUsable(materialId, batch);
            InvStock stock = getStock(materialId, warehouseId, batch);
            BigDecimal available = availableOf(stock);
            if (available.compareTo(quantity) < 0) {
                throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                        notEnoughMessage(stock, available, quantity) + batchHint(materialId, warehouseId, batch));
            }
            deduct(materialId, warehouseId, stock, quantity, transType, bizType, bizId, bizNo, result);
            stockDailyService.capture(LocalDate.now(), materialId);
            return result;
        }

        // 未指定批次：跨批分配。FEFO 时按效期重排（无效期排最后），FIFO 走 DEFAULT 优先 + 建账最早
        boolean fefo = STRATEGY_FEFO.equalsIgnoreCase(strategy);
        List<InvStock> candidates = new ArrayList<>(stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .apply("quantity - COALESCE(locked_qty, 0) > 0")
                .last("ORDER BY CASE WHEN batch_no = '" + BATCH_DEFAULT + "' THEN 0 ELSE 1 END, "
                        + "created_time ASC, id ASC")));
        if (candidates.size() > 1) {
            Map<String, BaseBatch> archives = batchArchives(materialId);
            candidates.sort(allocationOrder(fefo, archives));
        }
        BigDecimal totalAvailable = candidates.stream().map(this::availableOf)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (totalAvailable.compareTo(quantity) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    "库存不足：跨 " + candidates.size() + " 个批次可用 "
                            + totalAvailable.stripTrailingZeros().toPlainString()
                            + "，需要 " + quantity.stripTrailingZeros().toPlainString());
        }
        BigDecimal remaining = quantity;
        for (InvStock stock : candidates) {
            if (remaining.signum() <= 0) {
                break;
            }
            BigDecimal take = availableOf(stock).min(remaining);
            if (take.signum() <= 0) {
                continue;
            }
            deduct(materialId, warehouseId, stock, take, transType, bizType, bizId, bizNo, result);
            remaining = remaining.subtract(take);
        }
        stockDailyService.capture(LocalDate.now(), materialId);
        return result;
    }

    /** 单批扣减 + 写流水 + 累加分配结果 */
    private void deduct(Long materialId, Long warehouseId, InvStock stock, BigDecimal qty,
                        String transType, String bizType, Long bizId, String bizNo, IssueResult result) {
        BigDecimal unitCost = nz(stock.getCostPrice());
        BigDecimal newQty = nz(stock.getQuantity()).subtract(qty);
        stock.setQuantity(newQty);
        stockMapper.updateById(stock); // @Version 乐观锁：并发下更新 0 行会抛异常整单回滚
        BigDecimal amount = qty.multiply(unitCost).setScale(4, RoundingMode.HALF_UP);
        writeTransaction(materialId, warehouseId, stock.getBatchNo(), transType, bizType, bizId, bizNo,
                qty.negate(), amount, newQty, null, STATUS_UNRESTRICTED);

        IssueResult.Allocation allocation = new IssueResult.Allocation();
        allocation.setBatchNo(stock.getBatchNo());
        allocation.setQty(qty);
        allocation.setUnitCost(unitCost);
        allocation.setAmount(amount);
        result.getAllocations().add(allocation);
        result.setTotalQty(result.getTotalQty().add(qty));
        result.setTotalCostAmount(result.getTotalCostAmount().add(amount));
    }

    /** 可用量 = 非限制数量 - 锁定数量 */
    private BigDecimal availableOf(InvStock stock) {
        if (stock == null) {
            return BigDecimal.ZERO;
        }
        return nz(stock.getQuantity()).subtract(nz(stock.getLockedQty()));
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
        return transferStatus(materialId, warehouseId, BATCH_DEFAULT, quantity, fromStatus, toStatus,
                transType, bizType, bizId, bizNo);
    }

    /**
     * 库存状态转移（带批次，M16）：批次为空按 DEFAULT 桶搬。
     * 放行（M15）要按「入库流水上的真实批次」搬，否则多批次物料会把别的批次的量算进来。
     *
     * @return 该批次目标状态转移后的数量
     */
    @Transactional
    public BigDecimal transferStatus(Long materialId, Long warehouseId, String batchNo, BigDecimal quantity,
                                     String fromStatus, String toStatus, String transType,
                                     String bizType, Long bizId, String bizNo) {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "转移数量必须大于 0");
        }
        String batch = normalizeBatch(batchNo);
        String from = normalizeStatus(fromStatus);
        String to = normalizeStatus(toStatus);
        if (from.equals(to)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "源状态与目标状态不能相同");
        }
        String fromCol = columnOf(from);
        String toCol = columnOf(to);

        int updated = stockMapper.moveStatusQty(materialId, warehouseId, batch, fromCol, toCol, quantity);
        if (updated == 0) {
            InvStock current = getStock(materialId, warehouseId, batch);
            BigDecimal now = current == null ? BigDecimal.ZERO : statusQty(current, from);
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    statusLabel(from) + "不足（批次 " + batch + "）：现有 " + now.stripTrailingZeros().toPlainString()
                            + "，需要 " + quantity.stripTrailingZeros().toPlainString());
        }
        InvStock stock = getStock(materialId, warehouseId, batch);
        BigDecimal cost = stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice());
        BigDecimal costAmount = quantity.multiply(cost);
        // 两条镜像流水：源状态出、目标状态入，余额各记「变动后该状态的数量」（本批次）
        writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
                quantity.negate(), costAmount, statusQty(stock, from), null, from);
        writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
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
        return adjustQty(materialId, warehouseId, BATCH_DEFAULT, diffQty, price, transType, bizType, bizId, bizNo);
    }

    /**
     * 库存修正（M16-B，带批次）：盘点按批修正账面。批次为空按 DEFAULT 桶。
     * 盘盈按盘点快照单价重算**该批**移动加权成本，盘亏只扣该批数量。
     */
    @Transactional
    public BigDecimal adjustQty(Long materialId, Long warehouseId, String batchNo, BigDecimal diffQty,
                                BigDecimal price, String transType, String bizType, Long bizId, String bizNo) {
        return doAdjustQty(materialId, warehouseId, batchNo, diffQty, price, transType, bizType, bizId, bizNo)
                .balanceQty();
    }

    /** 账实修正并返回写入的流水（M42：盘点记账要逐行拿 cost_amount 做净额聚合），语义同 {@link #adjustQty} */
    @Transactional
    public InvTransaction adjustQtyTx(Long materialId, Long warehouseId, String batchNo, BigDecimal diffQty,
                                      BigDecimal price, String transType, String bizType, Long bizId, String bizNo) {
        return doAdjustQty(materialId, warehouseId, batchNo, diffQty, price, transType, bizType, bizId, bizNo)
                .flow();
    }

    /** 账实修正最终实现：返回「最新结存数量 + 写入的流水」 */
    private AdjustQtyOutcome doAdjustQty(Long materialId, Long warehouseId, String batchNo, BigDecimal diffQty,
                                         BigDecimal price, String transType, String bizType,
                                         Long bizId, String bizNo) {
        if (diffQty == null || diffQty.compareTo(BigDecimal.ZERO) == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "修正数量不能为 0");
        }
        String batch = normalizeBatch(batchNo);
        // M68 第二处守卫：盘亏不许动冻结件，盘盈要按号建档（本方法不经过 assertSerialOutbound）
        assertSerialAdjust(materialId, batch, diffQty);
        InvStock stock = getOrCreateStock(materialId, warehouseId, batch);
        BigDecimal oldQty = nz(stock.getQuantity());
        BigDecimal newQty = oldQty.add(diffQty);
        if (newQty.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                    "修正后库存不能为负（批次 " + batch + "）：当前 " + oldQty.toPlainString()
                            + "，修正 " + diffQty.toPlainString());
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

        InvTransaction flow = writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
                diffQty, diffQty.abs().multiply(price == null ? oldCost : price), newQty, null,
                STATUS_UNRESTRICTED);
        stockDailyService.capture(LocalDate.now(), materialId);
        return new AdjustQtyOutcome(newQty, flow);
    }

    /** 账实修正结果：结存数量给老调用方，流水给需要幂等键与逐行金额的记账场景（M42） */
    private record AdjustQtyOutcome(BigDecimal balanceQty, InvTransaction flow) {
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
     * 查询某业务单据、某物料的出库成本合计（供销售出库自动记账结转成本）。
     *
     * <p>M16-B 起一次出库可能跨多个批次、产生多条流水，取「最近一条」会漏算，
     * 必须按「单据 + 物料 + 出库类型」求和；同一单据同一物料有多行明细时，
     * 调用方要按明细行累进扣减后算差额，或直接用 {@code IssueResult.totalCostAmount}。
     */
    public BigDecimal outCostAmount(Long bizId, String bizType, Long materialId, String transType) {
        List<InvTransaction> txs = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizId, bizId)
                .eq(InvTransaction::getBizType, bizType)
                .eq(InvTransaction::getMaterialId, materialId)
                .eq(InvTransaction::getTransType, transType));
        return txs.stream().map(tx -> tx.getCostAmount() == null ? BigDecimal.ZERO : tx.getCostAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 该物料在该仓的总结存（所有批次非限制库存之和），跨批出库后返回给调用方做「变动后结存」 */
    public BigDecimal totalStock(Long materialId, Long warehouseId) {
        return stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                        .eq(InvStock::getMaterialId, materialId)
                        .eq(InvStock::getWarehouseId, warehouseId))
                .stream().map(s -> nz(s.getQuantity())).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 该物料仓有几个「真实批次」（非 DEFAULT 且有结存），盘点未指定批次时用它判断能不能按默认桶盘 */
    public long countBatches(Long materialId, Long warehouseId) {
        return stockMapper.selectCount(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .ne(InvStock::getBatchNo, BATCH_DEFAULT)
                .gt(InvStock::getQuantity, BigDecimal.ZERO));
    }

    public InvStock getStock(Long materialId, Long warehouseId) {
        return getStock(materialId, warehouseId, BATCH_DEFAULT);
    }

    /**
     * 按批次取台账行。批次为空/空白一律落到 DEFAULT 桶（不留 null：唯一索引对 null 是分开的，
     * 留 null 会造出重复行）。
     */
    public InvStock getStock(Long materialId, Long warehouseId, String batchNo) {
        return stockMapper.selectOne(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .eq(InvStock::getBatchNo, normalizeBatch(batchNo))
                // 唯一索引保证同一「物料+仓库+批次」只有一行；LIMIT 1 + 固定排序只是兜底，
                // 万一历史库有重复行也取最新建的那行，避免每次取到不同行导致成本跳变
                .orderByAsc(InvStock::getId)
                .last("LIMIT 1"));
    }

    /** 批次号归一：空 → DEFAULT，去空格，长度不得超列宽 */
    public static String normalizeBatch(String batchNo) {
        if (batchNo == null || batchNo.isBlank()) {
            return BATCH_DEFAULT;
        }
        String b = batchNo.trim();
        if (b.length() > BATCH_MAX_LENGTH) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "批次号过长（最多 " + BATCH_MAX_LENGTH + " 个字符）：" + b);
        }
        return b;
    }

    /**
     * 出库可用性守卫（M16-C）：显式指定批次时，冻结或过期一律拒绝。
     * 只对指定批次生效——自动分配时过期批次会被 FEFO/FIFO 排到最后，
     * 若最终仍要动用它，说明可用量本就不够，报 30001 比报「批次过期」更接近事实。
     */
    // ---------------------------------------------------------------- 序列号（M65）

    /**
     * 按「单据行」入库：序列号物料把行内 serial_nos 展开成 N 次「1 件」的入库，其余物料走原路径。
     *
     * @param serialNosRaw 逗号/换行分隔的序列号清单（只有 tracking=SERIAL 的物料会用到）
     * @return 实际入库的桶（序列号物料是该行序列号的逗号串，其余是批次号），调用方写回单据行
     */
    @Transactional
    public String increaseForLine(Long materialId, Long warehouseId, String batchNo, String serialNosRaw,
                                  BigDecimal quantity, BigDecimal price, String transType, String bizType,
                                  Long bizId, String bizNo, QualityTag qualityTag, String stockStatus) {
        return increaseForLine(materialId, warehouseId, batchNo == null ? null : BatchInfo.of(batchNo), serialNosRaw,
                quantity, price, transType, bizType, bizId, bizNo, qualityTag, stockStatus);
    }

    /** 按「单据行」入库（带批次属性）：序列号物料忽略批次属性（序列号不是批次，效期不落档案） */
    @Transactional
    public String increaseForLine(Long materialId, Long warehouseId, BatchInfo batch, String serialNosRaw,
                                  BigDecimal quantity, BigDecimal price, String transType, String bizType,
                                  Long bizId, String bizNo, QualityTag qualityTag, String stockStatus) {
        if (!serialService.isSerialManaged(materialId)) {
            increase(materialId, warehouseId, batch, quantity, price, transType, bizType, bizId, bizNo,
                    qualityTag, stockStatus);
            return normalizeBatch(batch == null ? null : batch.getBatchNo());
        }
        List<String> serialNos = requireSerialNos(materialId, serialNosRaw, quantity);
        for (String serialNo : serialNos) {
            increase(materialId, warehouseId, serialNo, BigDecimal.ONE, price, transType, bizType, bizId, bizNo,
                    qualityTag, stockStatus);
        }
        return SerialNos.join(serialNos);
    }

    /**
     * 按「单据行」出库：序列号物料逐件扣减并合并成本；其余物料走原路径（未指定批次时跨批分配）。
     * 调用方把 {@link IssueResult#batchNos()} 写回单据行的 batch_no（与跨批出库的既有语义一致）。
     */
    @Transactional
    public IssueResult issueForLine(Long materialId, Long warehouseId, String batchNo, String serialNosRaw,
                                    BigDecimal quantity, String transType, String bizType, Long bizId, String bizNo) {
        return issueForLine(materialId, warehouseId, batchNo, serialNosRaw, quantity,
                transType, bizType, bizId, bizNo, null);
    }

    /** 按「单据行」出库（带分配策略）：序列号物料每件就是一个桶，策略对它没有意义，忽略即可 */
    @Transactional
    public IssueResult issueForLine(Long materialId, Long warehouseId, String batchNo, String serialNosRaw,
                                    BigDecimal quantity, String transType, String bizType, Long bizId, String bizNo,
                                    String strategy) {
        if (!serialService.isSerialManaged(materialId)) {
            return issue(materialId, warehouseId, batchNo, quantity, transType, bizType, bizId, bizNo, strategy);
        }
        List<String> serialNos = requireSerialNos(materialId, serialNosRaw, quantity);
        IssueResult merged = new IssueResult();
        for (String serialNo : serialNos) {
            IssueResult one = issue(materialId, warehouseId, serialNo, BigDecimal.ONE,
                    transType, bizType, bizId, bizNo);
            merged.getAllocations().addAll(one.getAllocations());
            merged.setTotalQty(merged.getTotalQty().add(one.getTotalQty()));
            merged.setTotalCostAmount(merged.getTotalCostAmount().add(one.getTotalCostAmount()));
        }
        return merged;
    }

    /** 按「单据行」按原价扣减（采购退货用）：序列号物料逐件扣，其余物料走原路径 */
    @Transactional
    public void decreaseAtCostForLine(Long materialId, Long warehouseId, String batchNo, String serialNosRaw,
                                      BigDecimal quantity, BigDecimal unitCost, String transType, String bizType,
                                      Long bizId, String bizNo) {
        if (!serialService.isSerialManaged(materialId)) {
            decreaseAtCost(materialId, warehouseId, batchNo, quantity, unitCost, transType, bizType, bizId, bizNo);
            return;
        }
        List<String> serialNos = requireSerialNos(materialId, serialNosRaw, quantity);
        for (String serialNo : serialNos) {
            decreaseAtCost(materialId, warehouseId, serialNo, BigDecimal.ONE, unitCost,
                    transType, bizType, bizId, bizNo);
        }
    }

    /** 序列号清单必填且个数必须等于数量（序列号物料不存在「只给一半」） */
    private List<String> requireSerialNos(Long materialId, String serialNosRaw, BigDecimal quantity) {
        List<String> serialNos = SerialNos.parse(serialNosRaw);
        if (serialNos.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料「" + materialName(materialId) + "」按序列号管理，必须逐件指定序列号");
        }
        if (quantity != null && quantity.compareTo(BigDecimal.valueOf(serialNos.size())) != 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "数量 " + quantity.stripTrailingZeros().toPlainString() + " 与序列号个数 "
                            + serialNos.size() + " 不一致");
        }
        return serialNos;
    }

    /** 序列号入库守卫：数量必须 1、桶名必须是序列号本身、该件不能已在任一仓库有量（退货回库时桶为 0，放行） */
    private void assertSerialInbound(Long materialId, String batch, BigDecimal quantity) {
        if (!serialService.isSerialManaged(materialId)) {
            return;
        }
        if (BATCH_DEFAULT.equals(batch)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料「" + materialName(materialId) + "」按序列号管理，必须逐件指定序列号");
        }
        if (quantity.compareTo(BigDecimal.ONE) != 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料按序列号管理，每次只能入库 1 件（当前 "
                            + quantity.stripTrailingZeros().toPlainString() + "）");
        }
        Long inStock = stockMapper.selectCount(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getBatchNo, batch)
                .apply("quantity - COALESCE(locked_qty, 0) > 0"));
        if (inStock != null && inStock > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "序列号 " + batch + " 已有库存在账，不能重复入库（退回请走退货单或期初）");
        }
    }

    /** 序列号处置报废（M70）：专用流水类型，只有处置单会写 */
    public static final String TRANS_SERIAL_SCRAP = "SERIAL_SCRAP";

    /** 采购退货（M43 写入的流水类型）：退货回供应商是「不合格品的正规出口」之一，放行冻结件 */
    private static final String TRANS_PUR_RET = "PUR_RET";

    /** 序列号出库守卫：必须指定具体序列号，禁止「未指定批次 → 跨批自动分配」 */
    private void assertSerialOutbound(Long materialId, String batch) {
        assertSerialOutbound(materialId, batch, null);
    }

    /**
     * @param transType 移动类型：只有处置报废与采购退货两种「不合格品正规出口」放行冻结件（M70 D2）。
     *                  其余一律拦——被冻结的货除了报废、退供应商，就只剩「解冻后正常使用」这条路。
     *                  已报废（SCRAPPED）的件任何类型都拦，重复审核不会再扣一次账。
     */
    private void assertSerialOutbound(Long materialId, String batch, String transType) {
        if (!serialService.isSerialManaged(materialId)) {
            return;
        }
        if (BATCH_DEFAULT.equals(batch)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料「" + materialName(materialId) + "」按序列号管理，出库必须逐件指定序列号");
        }
        // M68：冻结件与无档案件一律不许出库。挂在这里而不是各单据服务里——销售/委外/退货/调拨/
        // 手工其他出库全部经过本方法，一处生效全链覆盖（设计 D2 第一处）
        boolean allowFrozen = TRANS_SERIAL_SCRAP.equals(transType) || TRANS_PUR_RET.equals(transType);
        serialService.assertReleasable(materialId, batch, allowFrozen, "出库");
    }

    /**
     * 账实修正的件级守卫（M68）：盘亏拦冻结件、盘盈按号建档。
     *
     * <p>{@code doAdjustQty} 自己算差异、自己改账面，<b>不经过</b> {@code assertSerialOutbound}
     * （盘点盘亏走的是 {@code InvCheckService → adjustQtyTx}）；少了这一处，冻结件能被一张盘点单悄悄扣掉。</p>
     */
    private void assertSerialAdjust(Long materialId, String batch, BigDecimal diffQty) {
        if (!serialService.isSerialManaged(materialId)) {
            return;
        }
        if (BATCH_DEFAULT.equals(batch)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料「" + materialName(materialId) + "」按序列号管理，账实修正必须逐件指定序列号");
        }
        if (diffQty.signum() < 0) {
            // 盘亏是「这件没了」：连档案都没有说明账上本来就没这件，先报库存不足（30001），
            // 与出库口的既有语义一致；有档案才谈得上冻结
            if (serialService.find(materialId, batch) == null) {
                throw new BusinessException(ErrorCode.STOCK_NOT_ENOUGH,
                        "序列号 " + batch + " 在库无记录，不能盘亏；请核对号是否输错");
            }
            serialService.assertReleasable(materialId, batch, false, "盘亏");
        } else {
            // 盘盈属于「东西多出来了」，得先记账再谈冻结；顺手建档，避免造出无档案的库存
            serialService.ensure(materialId, batch, SerialService.SOURCE_ADJUST, null);
        }
    }

    /** 序列号首次建档的来源（比批次多认 PROD_RECEIPT / OPENING_IN） */
    private String serialSourceOf(String transType) {
        if (transType == null) {
            return SerialService.SOURCE_MANUAL;
        }
        return switch (transType) {
            case "PUR_IN" -> SerialService.SOURCE_PURCHASE;
            // SUBCON_IN：委外收货回厂的成品，是我方工艺在供应商处加工出来的，与自制同属「生产来源」
            // （否则追溯里这条链会被标成 MANUAL，用户看不出它是加工出来的）
            case "MES_IN", "PROD_RECEIPT", "SUBCON_IN" -> SerialService.SOURCE_PRODUCTION;
            case "CHECK_IN", "OPENING_IN" -> SerialService.SOURCE_ADJUST;
            default -> SerialService.SOURCE_MANUAL;
        };
    }

    /** 物料名（错误提示用）：查不到退回 id，不让一次提示把业务挡住 */
    private boolean isSerialTracked(Long materialId) {
        BaseMaterial material = materialId == null ? null : baseMaterialMapper.selectById(materialId);
        return material != null && "SERIAL".equals(material.getTracking());
    }

    private String materialName(Long materialId) {
        if (materialId == null) {
            return "";
        }
        BaseMaterial material = baseMaterialMapper.selectById(materialId);
        return material == null ? ("#" + materialId) : material.getName();
    }

    private void assertBatchUsable(Long materialId, String batch) {
        if (BATCH_DEFAULT.equals(batch)) {
            return;
        }
        batchService.assertUsableForOutbound(batchService.find(materialId, batch), batch);
    }

    /** 一次取回该物料的全部批次档案，供 FEFO 排序（避免逐个查库） */
    private Map<String, BaseBatch> batchArchives(Long materialId) {
        Map<String, BaseBatch> map = new HashMap<>();
        for (BaseBatch archive : batchService.findByMaterial(materialId)) {
            map.put(archive.getBatchNo(), archive);
        }
        return map;
    }

    /**
     * 出库分配顺序（M16-C）。
     *
     * <p>三档优先：0 = 效期内可用；1 = 效期未知（无档案或未维护失效日期，含 DEFAULT 桶）；
     * 2 = 已过期或已冻结。<b>过期/冻结批次永远垫底</b>——它们可以被「只剩这些货」兜底动用，
     * 但绝不能被策略主动挑出来发料（FEFO 按日期升序会把临期排前面，不垫底就等于系统性地优先发过期料）。
     *
     * <p>档内顺序：FEFO 按失效日期升序（无效期垫底），FIFO 保持 M16-B 基线——DEFAULT 优先，再按建账时间。
     */
    private Comparator<InvStock> allocationOrder(boolean fefo, Map<String, BaseBatch> archives) {
        if (fefo) {
            return Comparator
                    .comparingInt((InvStock s) -> batchTier(archives.get(s.getBatchNo())))
                    .thenComparing((InvStock s) -> {
                        BaseBatch archive = archives.get(s.getBatchNo());
                        return archive == null ? null : archive.getExpiryDate();
                    }, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(InvStock::getCreatedTime, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(InvStock::getId);
        }
        return Comparator
                .comparingInt((InvStock s) -> batchTier(archives.get(s.getBatchNo())))
                .thenComparingInt(s -> BATCH_DEFAULT.equals(s.getBatchNo()) ? 0 : 1)
                .thenComparing(InvStock::getCreatedTime, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(InvStock::getId);
    }

    /** 0 效期内可用 / 1 效期未知 / 2 已过期或已冻结 */
    private int batchTier(BaseBatch archive) {
        if (archive == null || archive.getExpiryDate() == null) {
            return batchService.isFrozen(archive) ? 2 : 1;
        }
        if (batchService.isExpired(archive) || batchService.isFrozen(archive)) {
            return 2;
        }
        return 1;
    }

    /** 流水类型 → 批次建档来源（首次建档时记录，事后可回答「这个批次是怎么来的」） */
    private String sourceTypeOf(String transType) {
        if (transType == null) {
            return BatchService.SOURCE_MANUAL;
        }
        return switch (transType) {
            case "PUR_IN" -> BatchService.SOURCE_PURCHASE;
            case "MES_IN" -> BatchService.SOURCE_PRODUCTION;
            case "CHECK_IN" -> BatchService.SOURCE_ADJUST;
            default -> BatchService.SOURCE_MANUAL;
        };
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

    /**
     * 「其它批次还有货」的提示：只列前 3 个有可用量的批次，避免错误文案过长。
     * 批次化后最常见的新手困惑就是「明明有货却报库存不足」，文案必须点名批次。
     */
    private String batchHint(Long materialId, Long warehouseId, String currentBatch) {
        List<InvStock> others = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .ne(InvStock::getBatchNo, currentBatch)
                .gt(InvStock::getQuantity, BigDecimal.ZERO)
                .orderByDesc(InvStock::getQuantity)
                .last("LIMIT 3"));
        if (others.isEmpty()) {
            return "";
        }
        // 序列号物料的桶名就是序列号，提示「请指定批次」会让用户去找一个不存在的批次号（M65 真机踩到）
        boolean serial = isSerialTracked(materialId);
        StringBuilder sb = new StringBuilder(serial
                ? "（该序列号在本仓无可用量，可能已出库或在其它仓；同物料其它在库号："
                : "（同一物料其它批次尚有可用量：");
        for (int i = 0; i < others.size(); i++) {
            InvStock s = others.get(i);
            if (i > 0) {
                sb.append("、");
            }
            if (serial) {
                sb.append(s.getBatchNo());
            } else {
                sb.append("批次 ").append(s.getBatchNo()).append(" ")
                        .append(nz(s.getQuantity()).stripTrailingZeros().toPlainString());
            }
        }
        return sb.append(serial ? "）" : "，请指定批次出库）").toString();
    }

    private InvStock getOrCreateStock(Long materialId, Long warehouseId) {
        return getOrCreateStock(materialId, warehouseId, BATCH_DEFAULT);
    }

    /** 按「物料 + 仓库 + 批次」建行；批次必须参与查询，否则会拿到别的批次行去 updateById */
    private InvStock getOrCreateStock(Long materialId, Long warehouseId, String batchNo) {
        String batch = normalizeBatch(batchNo);
        InvStock stock = getStock(materialId, warehouseId, batch);
        if (stock == null) {
            stock = new InvStock();
            stock.setMaterialId(materialId);
            stock.setWarehouseId(warehouseId);
            stock.setBatchNo(batch);
            stock.setQuantity(BigDecimal.ZERO);
            stock.setQcQty(BigDecimal.ZERO);
            stock.setBlockedQty(BigDecimal.ZERO);
            stock.setLockedQty(BigDecimal.ZERO);
            stock.setCostPrice(BigDecimal.ZERO);
            stockMapper.insert(stock);
        }
        return stock;
    }

    /**
     * 成本重估（M22-B）：只改台账单价、只写一条 {@code COST_ADJ} 流水，不动数量。
     *
     * <p>口径（{@code docs/finished-goods-cost-revaluation-design.md} §3）：
     * 差额 = (新单价 − 旧单价) × <b>在手量</b>。已出库部分的成本已经结转进销售成本，
     * 这里追溯会把已生成的凭证改得自相矛盾，那部分差异留给 M21-C 的差异分摊。
     *
     * <p>必须传新单价而不是目标总额：总额除以入库量是「工单单位成本」，只有调用方
     * 知道入库量是多少（台账上的在手量可能已经出库了一部分）。
     */
    @Transactional
    /**
     * 成本重估（M22-B / M22-C-1）。
     *
     * <p><b>为什么按「入库单数量 × 单价差」而不是「整批在手量」</b>：同一批次（同物料同仓同批）
     * 往往叠着多张入库单，各自的入库单价不同。按整批在手量算差额并直接把 cost_price 置成新单价，
     * 等于把别的单的成本一起改掉（真机实测：重估工单 A 的 1 件，把同批 20 件全按 A 的目标单价重算）。
     * 移动平均下正确做法是只把「本单未出库部分」的差价计入库存金额，均价由新金额 / 在手量重算。
     *
     * <p>已出库部分不追溯：数量取 min(原入库数量, 当前在手量)，出库部分的差价留给 M21-C 的差异分摊。
     */
    public CostAdjustResult adjustCost(Long materialId, Long warehouseId, String batchNo,
                                       BigDecimal adjustQty, BigDecimal oldUnitPrice, BigDecimal newUnitPrice,
                                       String transType, String bizType, Long bizId, String bizNo, String remark) {
        if (materialId == null || warehouseId == null || newUnitPrice == null
                || newUnitPrice.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料、仓库、新单价不能为空且不能为负");
        }
        if (adjustQty == null || adjustQty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "调整数量必须大于 0");
        }
        if (oldUnitPrice == null || oldUnitPrice.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "原单价不能为空且不能为负");
        }
        String batch = normalizeBatch(batchNo);
        InvStock stock = getStock(materialId, warehouseId, batch);
        if (stock == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "台账行不存在，无法重估成本");
        }
        BigDecimal totalQty = nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
        if (totalQty.compareTo(BigDecimal.ZERO) <= 0) {
            // 货已经发完：没有可调整的量，也不能靠它去改历史已结转的金额
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该批次当前在手量 0，无法重估成本");
        }
        // 已出库部分不追溯：只调整还在库里的那些
        BigDecimal qty = adjustQty.min(totalQty);
        BigDecimal oldStockAmount = nz(stock.getCostPrice()).multiply(totalQty).setScale(4, RoundingMode.HALF_UP);
        BigDecimal diff = newUnitPrice.subtract(oldUnitPrice).multiply(qty).setScale(4, RoundingMode.HALF_UP);
        BigDecimal newStockAmount = oldStockAmount.add(diff);
        if (newStockAmount.signum() < 0) {
            // 负差额大于整批结存金额（原单价远高于均价且本单占满整批）：金额封底 0，差额随之收敛
            newStockAmount = BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
            diff = newStockAmount.subtract(oldStockAmount);
        }
        BigDecimal newAvgPrice = newStockAmount.divide(totalQty, 4, RoundingMode.HALF_UP);

        stock.setCostPrice(newAvgPrice);
        stockMapper.updateById(stock); // @Version 乐观锁：并发改同一行会更新 0 行并抛异常整单回滚

        InvTransaction flow = writeTransaction(materialId, warehouseId, batch, transType, bizType, bizId, bizNo,
                BigDecimal.ZERO, diff, totalQty, null, null, remark);
        return CostAdjustResult.builder()
                .revaluedQty(qty)
                .oldPrice(oldUnitPrice)
                .newPrice(newUnitPrice)
                .oldAmount(oldUnitPrice.multiply(qty).setScale(4, RoundingMode.HALF_UP))
                .newAmount(newUnitPrice.multiply(qty).setScale(4, RoundingMode.HALF_UP))
                .diffAmount(diff)
                .stockAvgPrice(newAvgPrice)
                .transId(flow.getId())
                .build();
    }

    private InvTransaction writeTransaction(Long materialId, Long warehouseId, String batchNo,
                                            String transType, String bizType,
                                            Long bizId, String bizNo, BigDecimal quantity, BigDecimal costAmount,
                                            BigDecimal balanceQty, QualityTag qualityTag, String stockStatus) {
        return writeTransaction(materialId, warehouseId, batchNo, transType, bizType, bizId, bizNo,
                quantity, costAmount, balanceQty, qualityTag, stockStatus, null);
    }

    private InvTransaction writeTransaction(Long materialId, Long warehouseId, String batchNo,
                                            String transType, String bizType,
                                            Long bizId, String bizNo, BigDecimal quantity, BigDecimal costAmount,
                                            BigDecimal balanceQty, QualityTag qualityTag, String stockStatus,
                                            String remark) {
        InvTransaction tx = new InvTransaction();
        tx.setMaterialId(materialId);
        tx.setWarehouseId(warehouseId);
        tx.setBatchNo(normalizeBatch(batchNo));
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
        if (StringUtils.hasText(remark)) {
            tx.setRemark(remark);
        }
        transactionMapper.insert(tx);
        return tx;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
