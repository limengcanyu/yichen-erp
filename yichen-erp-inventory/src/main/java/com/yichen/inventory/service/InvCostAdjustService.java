package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CostAdjustResult;
import com.yichen.inventory.dto.CostAdjustOutcome;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvCostAdjustMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 产成品成本重估单（M22-B）。
 *
 * <p>职责边界：本服务只做「单据」——找到工单对应的入库流水、算新单价、落单；
 * 台账与流水由 {@link InventoryService#adjustCost} 负责。库存在前、单据在后，
 * 让库存层不依赖单据表，单据层可以随时改字段而不动核心。
 *
 * <p>三个口径（{@code docs/finished-goods-cost-revaluation-design.md}）：
 * <ul>
 *   <li>新单价 = 目标成本总额 / <b>原入库数量</b>（单位成本是工单属性，与在手量无关）；</li>
 *   <li>差额 = (新单价 − 原入库单价) × <b>min(原入库数量, 当前在手量)</b>——
 *       同一批次常叠着多张入库单，按整批在手量算会把别的单的成本一起改掉（M22-C-1 真机修正）；
 *       已出库部分已结转，不追溯，留给 M21-C 的差异分摊；</li>
 *   <li>|目标 − 原入库金额| &lt; 0.01 时落 SKIPPED 单、不动账，让「为什么没改」有据可查。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class InvCostAdjustService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 差额小于这个数视为一致：两边各自四位舍入，反复生成调整单只会污染台账 */
    private static final BigDecimal MIN_DIFF = new BigDecimal("0.01");

    private final InvCostAdjustMapper adjustMapper;
    private final InvTransactionMapper transactionMapper;
    private final InventoryService inventoryService;

    /**
     * 按工单把已入库的成品金额重估到目标材料成本总额。
     *
     * @param workOrderNo  MES 工单号（等于原入库流水的 biz_no）
     * @param targetAmount 目标材料成本总额（>0）
     */
    @Transactional
    public CostAdjustOutcome adjustByWorkOrder(String workOrderNo, BigDecimal targetAmount) {
        if (!StringUtils.hasText(workOrderNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "工单号不能为空");
        }
        if (targetAmount == null || targetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "目标材料成本总额必须大于 0");
        }
        InvTransaction inbound = transactionMapper.selectOne(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                .eq(InvTransaction::getBizNo, workOrderNo.trim())
                .eq(InvTransaction::getTransType, "MES_IN")
                .orderByDesc(InvTransaction::getCreatedTime)
                .orderByDesc(InvTransaction::getId)
                .last("LIMIT 1"));
        if (inbound == null) {
            // 查不到就是没完工入库（或单号传错）：不能凭空造台账行，让调用方去核对
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单 " + workOrderNo + " 没有对应的完工入库流水");
        }
        if (inbound.getQuantity() == null || inbound.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库流水数量异常，无法重估");
        }
        String batch = InventoryService.normalizeBatch(inbound.getBatchNo());
        InvStock stock = inventoryService.getStock(inbound.getMaterialId(), inbound.getWarehouseId(), batch);
        BigDecimal onHand = stock == null ? BigDecimal.ZERO
                : nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));

        BigDecimal oldAmount = nz(inbound.getCostAmount());
        if (targetAmount.subtract(oldAmount).abs().compareTo(MIN_DIFF) < 0) {
            // 金额已经一致：留一张 SKIPPED 单，回答「这条工单为什么没有调整」
            String docNo = generateDocNo();
            InvCostAdjust skipped = buildEntity(docNo, workOrderNo, inbound, batch, onHand,
                    stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice()),
                    stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice()),
                    oldAmount, oldAmount, BigDecimal.ZERO, null, "SKIPPED");
            adjustMapper.insert(skipped);
            return outcome(skipped, inbound, onHand, "目标金额与已入账金额一致（差额 < 0.01）");
        }

        BigDecimal newPrice = targetAmount.divide(inbound.getQuantity(), 4, RoundingMode.HALF_UP);
        // 原入库单价取这张单自己的（cost_amount / quantity），不能用结存均价：
        // 结存均价是整批的平均数，多单混批时它代表不了这张单的成本
        BigDecimal inboundUnitPrice = nz(inbound.getCostAmount()).abs()
                .divide(inbound.getQuantity(), 4, RoundingMode.HALF_UP);
        // M22-C：金额是「材料 + 人工 + 费用」的制造成本合计，文案不再写「材料成本」，
        // 否则人工重估后单据上仍写着材料，对账时会误判成「人工没进去」
        String remark = "成本重估：工单 " + workOrderNo.trim() + " 目标成本 "
                + targetAmount.stripTrailingZeros().toPlainString();
        CostAdjustResult result = inventoryService.adjustCost(inbound.getMaterialId(), inbound.getWarehouseId(),
                batch, inbound.getQuantity(), inboundUnitPrice, newPrice,
                "COST_ADJ", "MES_WORK_ORDER", inbound.getId(), workOrderNo.trim(), remark);

        String docNo = generateDocNo();
        InvCostAdjust entity = buildEntity(docNo, workOrderNo, inbound, batch, result.getRevaluedQty(),
                result.getOldPrice(), result.getNewPrice(), result.getOldAmount(), result.getNewAmount(),
                result.getDiffAmount(), result.getTransId(), "ADJUSTED");
        entity.setRemark(remark + "（原 " + result.getOldAmount().stripTrailingZeros().toPlainString()
                + "，差 " + result.getDiffAmount().stripTrailingZeros().toPlainString() + "）");
        adjustMapper.insert(entity);
        return outcome(entity, inbound, result.getRevaluedQty(), null);
    }

    /** 按 id 取单据（管理端详情） */
    public InvCostAdjust get(Long id) {
        InvCostAdjust entity = adjustMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "成本调整单不存在");
        }
        return entity;
    }

    private InvCostAdjust buildEntity(String docNo, String workOrderNo, InvTransaction inbound, String batch,
                                      BigDecimal revaluedQty, BigDecimal oldPrice, BigDecimal newPrice,
                                      BigDecimal oldAmount, BigDecimal newAmount, BigDecimal diffAmount,
                                      Long transId, String status) {
        InvCostAdjust entity = new InvCostAdjust();
        entity.setDocNo(docNo);
        entity.setWorkOrderNo(workOrderNo.trim());
        entity.setMaterialId(inbound.getMaterialId());
        entity.setWarehouseId(inbound.getWarehouseId());
        entity.setBatchNo(batch);
        entity.setQuantity(inbound.getQuantity());
        entity.setRevaluedQty(revaluedQty);
        entity.setOldPrice(oldPrice);
        entity.setNewPrice(newPrice);
        entity.setOldAmount(oldAmount);
        entity.setNewAmount(newAmount);
        entity.setDiffAmount(diffAmount);
        entity.setTransId(transId);
        entity.setStatus(status);
        return entity;
    }

    private CostAdjustOutcome outcome(InvCostAdjust entity, InvTransaction inbound, BigDecimal onHand,
                                      String skippedReason) {
        return CostAdjustOutcome.builder()
                .status(entity.getStatus())
                .docNo(entity.getDocNo())
                .workOrderNo(entity.getWorkOrderNo())
                .materialId(entity.getMaterialId())
                .warehouseId(entity.getWarehouseId())
                .batchNo(entity.getBatchNo())
                .quantity(entity.getQuantity())
                .revaluedQty(onHand)
                .oldPrice(entity.getOldPrice())
                .newPrice(entity.getNewPrice())
                .oldAmount(entity.getOldAmount())
                .newAmount(entity.getNewAmount())
                .diffAmount(entity.getDiffAmount())
                .balanceQty(onHand)
                .skippedReason(skippedReason)
                .build();
    }

    /** 单号 CA + yyyyMMdd + '-' + 3 位流水（含已删行取号，避免删单后回退撞唯一索引） */
    private String generateDocNo() {
        String prefix = "CA" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        String max = adjustMapper.selectMaxDocNoIncludeDeleted(tenantId, prefix + "%");
        int seq = 1;
        if (max != null && max.length() > prefix.length()) {
            try {
                seq = Integer.parseInt(max.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
