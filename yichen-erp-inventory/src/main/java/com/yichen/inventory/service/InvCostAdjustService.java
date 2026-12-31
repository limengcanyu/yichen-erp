package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.CostAdjustVoucherPort;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CostAdjustResult;
import com.yichen.inventory.dto.CostAdjustOutcome;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvCostAdjustMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
@Slf4j
public class InvCostAdjustService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 差额小于这个数视为一致：两边各自四位舍入，反复生成调整单只会污染台账 */
    private static final BigDecimal MIN_DIFF = new BigDecimal("0.01");

    private final InvCostAdjustMapper adjustMapper;
    private final InvTransactionMapper transactionMapper;
    private final InventoryService inventoryService;
    /** 记账出口：finance 提供实现；单独跑 inventory（无 finance）时为空，降级为只改存货 */
    private final ObjectProvider<CostAdjustVoucherPort> voucherPortProvider;

    /**
     * 按工单把已入库的成品金额重估到目标总成本（M22-B 兼容签名：分项明细未知）。
     */
    @Transactional
    public CostAdjustOutcome adjustByWorkOrder(String workOrderNo, BigDecimal targetAmount) {
        return adjustByWorkOrder(workOrderNo, targetAmount, null, null, null);
    }

    /**
     * 按工单把已入库的成品金额重估到目标总成本（M22-C-3）。
     *
     * <p>M59-A 修正：工单分批入库时按各批数量比例分摊差额（最后一批吸收尾差）。
     * 旧实现只改「最新一张入库流水」——两批 2 件 + 3 件、目标 40 元的时候，
     * 它把第二批单独抬到 40，工单实际成本变成 12.8 + 40 = 52.8，与「工单成本 = 40」直接矛盾
     * （M59-A 真机验收暴露）。库存成本本来就按批次桶存，所以差额必须落到每一条入库流水上。
     *
     * @param workOrderNo        MES 工单号（等于原入库流水的 biz_no）
     * @param targetAmount       目标总成本（材料 + 人工 + 制造费用），>0
     * @param materialCostAmount 材料明细（可空，仅留痕）
     * @param laborCostAmount    人工明细（可空，仅留痕）
     * @param overheadCostAmount 制造费用明细（可空，仅留痕）
     */
    @Transactional
    public CostAdjustOutcome adjustByWorkOrder(String workOrderNo, BigDecimal targetAmount,
                                               BigDecimal materialCostAmount, BigDecimal laborCostAmount,
                                               BigDecimal overheadCostAmount) {
        if (!StringUtils.hasText(workOrderNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "工单号不能为空");
        }
        if (targetAmount == null || targetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "目标总成本必须大于 0");
        }
        String workOrder = workOrderNo.trim();
        // 查不到就是没完工入库（或单号传错）：不能凭空造台账行，让调用方去核对
        List<InvTransaction> inbounds = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                .eq(InvTransaction::getBizNo, workOrder)
                .eq(InvTransaction::getTransType, "MES_IN")
                .orderByAsc(InvTransaction::getId));
        if (inbounds.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单 " + workOrder + " 没有对应的完工入库流水");
        }
        List<InvTransaction> batches = new ArrayList<>();
        for (InvTransaction t : inbounds) {
            if (nz(t.getQuantity()).signum() > 0) {
                batches.add(t);
            }
        }
        if (batches.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库流水数量异常，无法重估");
        }
        BigDecimal totalQty = BigDecimal.ZERO;
        for (InvTransaction t : batches) {
            totalQty = totalQty.add(nz(t.getQuantity()));
        }

        // 起点 = 流水 cost_amount + 该流水已生效的重估差额：同一条流水可能被重估过，
        // 拿裸 cost_amount 当起点会把上一轮的差额抹掉（设计 D17）
        Map<Long, BigDecimal> adjustedByTrans = effectiveAdjustments(workOrder);
        BigDecimal currentTotal = BigDecimal.ZERO;
        for (InvTransaction t : batches) {
            currentTotal = currentTotal.add(nz(t.getCostAmount()).add(adjustedByTrans.getOrDefault(t.getId(), BigDecimal.ZERO)));
        }
        BigDecimal diff = targetAmount.subtract(currentTotal).setScale(4, RoundingMode.HALF_UP);

        if (diff.abs().compareTo(MIN_DIFF) < 0) {
            // 金额已经一致：留一张 SKIPPED 单，回答「这条工单为什么没有调整」
            InvTransaction last = batches.get(batches.size() - 1);
            String batch = InventoryService.normalizeBatch(last.getBatchNo());
            InvStock stock = inventoryService.getStock(last.getMaterialId(), last.getWarehouseId(), batch);
            BigDecimal onHand = stock == null ? BigDecimal.ZERO
                    : nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
            String docNo = generateDocNo();
            InvCostAdjust skipped = buildEntity(docNo, workOrder, last, batch, onHand,
                    stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice()),
                    stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice()),
                    currentTotal, currentTotal, BigDecimal.ZERO, null, "SKIPPED",
                    targetAmount, materialCostAmount, laborCostAmount, overheadCostAmount);
            adjustMapper.insert(skipped);
            // 金额一致不代表分项齐全：完工按默认价暂估、回读后目标恰好等于暂估价时走的就是这条分支，
            // 此时分项仍可能是 NULL。不回填就等于「这笔完工永远拆不出材料/工费」（设计 D4 补充）
            stampBreakdownOnReceipts(batches, materialCostAmount, laborCostAmount, overheadCostAmount,
                    targetAmount);
            return outcome(skipped, last, onHand, "目标金额与已入账金额一致（差额 < 0.01）");
        }

        List<InvCostAdjust> created = new ArrayList<>();
        BigDecimal allocated = BigDecimal.ZERO;
        BigDecimal revaluedTotal = BigDecimal.ZERO;
        BigDecimal realizedQtyTotal = BigDecimal.ZERO;
        BigDecimal realizedDiffTotal = BigDecimal.ZERO;
        BigDecimal bookedDiffTotal = BigDecimal.ZERO;
        BigDecimal balanceTotal = BigDecimal.ZERO;
        for (int i = 0; i < batches.size(); i++) {
            InvTransaction t = batches.get(i);
            BigDecimal q = nz(t.getQuantity());
            // 按数量比例分摊，最后一批吞掉四舍五入的尾差（否则合计会差几分钱）
            BigDecimal delta = (i == batches.size() - 1)
                    ? diff.subtract(allocated)
                    : diff.multiply(q).divide(totalQty, 4, RoundingMode.HALF_UP);
            allocated = allocated.add(delta);
            if (delta.signum() == 0) {
                continue;
            }
            BigDecimal current = nz(t.getCostAmount())
                    .add(adjustedByTrans.getOrDefault(t.getId(), BigDecimal.ZERO));
            // 分批分流（M89 补）：这批货已经发完时，台账没有金额载体，差额只能进销售成本
            // （借 6401 / 贷 5002）。此前只有单批入口 adjustByInbound 有这个分支，工单级重估
            // 遇到「月初就发完」的批次会直接抛「在手量 0，无法重估成本」把整次重估打回。
            BigDecimal onHand = onHandOf(t);
            InvCostAdjust one = onHand.signum() <= 0
                    ? adjustFullyRealized(t, delta, current, workOrder, targetAmount, materialCostAmount,
                            laborCostAmount, overheadCostAmount, LocalDate.now())
                    : adjustOne(t, delta, current, workOrder, targetAmount, materialCostAmount,
                            laborCostAmount, overheadCostAmount, batches.size() > 1, LocalDate.now());
            if (one == null) {
                continue;
            }
            created.add(one);
            revaluedTotal = revaluedTotal.add(nz(one.getRevaluedQty()));
            realizedQtyTotal = realizedQtyTotal.add(nz(one.getRealizedQty()));
            realizedDiffTotal = realizedDiffTotal.add(nz(one.getRealizedDiffAmount()));
            bookedDiffTotal = bookedDiffTotal.add(nz(one.getDiffAmount()));
            balanceTotal = balanceTotal.add(nz(one.getRevaluedQty()));
        }
        if (created.isEmpty()) {
            InvTransaction last = batches.get(batches.size() - 1);
            String batch = InventoryService.normalizeBatch(last.getBatchNo());
            String docNo = generateDocNo();
            InvCostAdjust skipped = buildEntity(docNo, workOrder, last, batch, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, currentTotal, currentTotal, BigDecimal.ZERO, null, "SKIPPED",
                    targetAmount, materialCostAmount, laborCostAmount, overheadCostAmount);
            adjustMapper.insert(skipped);
            return outcome(skipped, last, BigDecimal.ZERO, "差额按批次分摊后每批都小于 0.01，未动账");
        }

        InvCostAdjust head = created.get(0);
        List<String> docNos = new ArrayList<>();
        for (InvCostAdjust one : created) {
            docNos.add(one.getDocNo());
        }
        // 调整后的总额 = 目标额（Σ 各批 delta = diff）。不能写成「currentTotal + 在库差额」：
        // 已发完批次的差额不进台账（走 6401），那样算出的总额会小于目标额（M89 混合场景）
        BigDecimal newTotal = currentTotal.add(diff);
        // M91：三个分项回填到完工入库流水行本身。必须放在写库成功之后、返回之前——
        // 重估失败时流水一分不动，回填跟着一起回滚（同事务）
        stampBreakdownOnReceipts(batches, materialCostAmount, laborCostAmount, overheadCostAmount,
                targetAmount);
        return CostAdjustOutcome.builder()
                .status("ADJUSTED")
                .docNo(head.getDocNo())
                .docNos(String.join(",", docNos))
                .workOrderNo(workOrder)
                .materialId(head.getMaterialId())
                .warehouseId(head.getWarehouseId())
                .batchNo(head.getBatchNo())
                .quantity(totalQty)
                .revaluedQty(revaluedTotal)
                .realizedQty(realizedQtyTotal)
                .realizedDiffAmount(realizedDiffTotal)
                .targetAmount(targetAmount)
                .materialCostAmount(materialCostAmount)
                .laborCostAmount(laborCostAmount)
                .overheadCostAmount(overheadCostAmount)
                .oldPrice(currentTotal.divide(totalQty, 4, RoundingMode.HALF_UP))
                .newPrice(newTotal.divide(totalQty, 4, RoundingMode.HALF_UP))
                .oldAmount(currentTotal)
                .newAmount(newTotal)
                .diffAmount(bookedDiffTotal)
                .balanceQty(balanceTotal)
                .build();
    }

    /**
     * M91：把「材料 / 人工 / 制造费用」三个分项写回<b>完工入库流水行</b>本身（{@code inv_transaction}）。
     *
     * <p>为什么必须有这一步：MES 完工时材料成本常常还没回读出来，先按默认价<b>暂估</b>入库（无分项）；
     * 拿到材料成本后再调重估把总额改对。分项此前只落在 {@code inv_cost_adjust}（重估单），
     * 流水行的三列一直是 NULL —— 报表 ({@code ProductionCostSummaryMapper}) 的 {@code unsplit_count}
     * 按「三列全 NULL」统计，于是完工永远显示「未拆」，M86 的拆行一分钱也落不下去（真机 65 笔）。
     *
     * <p>分摊规则与差额分摊一致：按数量比例分到每批，最后一批吞掉四舍五入的尾差。分批入库时
     * 每行只拿到自己那份，不会像 {@code OpenApiWriteService.stampCostBreakdown} 那样每行都扛工单总额。
     *
     * <p>跳过条件：该行分项已经等于本次应分摊的值（差 &lt; 0.0001）。这样反复重估同一目标不会
     * 反复写库；也<b>不会</b>把「差异结转改了金额、分项没改」的行当成脏数据抹掉——这里比的是
     * 分摊值，不是「三项和 = cost_amount」那个等式（它会被 M87 差异结转合法打破，见设计 D7）。
     *
     * @param batches 已过滤掉「数量 &lt;= 0」的入库批次，与差额分摊用同一份列表，保证基数一致
     */
    private void stampBreakdownOnReceipts(List<InvTransaction> batches, BigDecimal material,
                                          BigDecimal labor, BigDecimal overhead,
                                          BigDecimal targetAmount) {
        if (batches == null || batches.isEmpty()) {
            return;
        }
        // 调用方没给分项（M22-B 老调用、M87 差异结转、M59-B 费用分摊）就不动流水：
        // 保持 M91 之前的行为，只改金额不改成本构成
        if (material == null && labor == null && overhead == null) {
            return;
        }
        BigDecimal totalQty = BigDecimal.ZERO;
        for (InvTransaction t : batches) {
            totalQty = totalQty.add(nz(t.getQuantity()));
        }
        if (totalQty.signum() <= 0) {
            return;
        }
        BigDecimal allocatedM = BigDecimal.ZERO;
        BigDecimal allocatedL = BigDecimal.ZERO;
        BigDecimal allocatedO = BigDecimal.ZERO;
        for (int i = 0; i < batches.size(); i++) {
            InvTransaction t = batches.get(i);
            boolean last = i == batches.size() - 1;
            BigDecimal q = nz(t.getQuantity());
            BigDecimal m = shareOf(material, q, totalQty, allocatedM, last);
            BigDecimal l = shareOf(labor, q, totalQty, allocatedL, last);
            BigDecimal o = shareOf(overhead, q, totalQty, allocatedO, last);
            if (m != null) {
                allocatedM = allocatedM.add(m);
            }
            if (l != null) {
                allocatedL = allocatedL.add(l);
            }
            if (o != null) {
                allocatedO = allocatedO.add(o);
            }
            if (sameAmount(t.getMaterialCostAmount(), m) && sameAmount(t.getLaborCostAmount(), l)
                    && sameAmount(t.getOverheadCostAmount(), o)) {
                continue;
            }
            // updateById 默认跳过 null，只写本次算出来的列；分项为空的列保持原样（区别于「0」= 真的没有）
            InvTransaction upd = new InvTransaction();
            upd.setId(t.getId());
            upd.setMaterialCostAmount(m);
            upd.setLaborCostAmount(l);
            upd.setOverheadCostAmount(o);
            transactionMapper.updateById(upd);
        }
        // 只告警不抛错：回填是重估的收尾动作，分项合计对不上目标额说明 MES 侧算错了，
        // 但货已经入库、金额已经改对，不能因为分项不一致把整次重估打回（同「自动重估失败只 WARN」）
        BigDecimal splitTotal = nz(material).add(nz(labor)).add(nz(overhead));
        if (targetAmount != null && splitTotal.subtract(targetAmount).abs().compareTo(MIN_DIFF) >= 0) {
            log.warn("工单 {} 的成本分项合计 {} 与目标成本 {} 不一致（差 {}），报表工费段会吸收差额",
                    batches.get(0).getBizNo(), splitTotal.stripTrailingZeros().toPlainString(),
                    targetAmount.stripTrailingZeros().toPlainString(),
                    splitTotal.subtract(targetAmount).stripTrailingZeros().toPlainString());
        }
    }

    /** 单列按数量分摊：最后一个批次取「总额 − 已分摊」，保证 Σ 精确等于入参总额 */
    private BigDecimal shareOf(BigDecimal total, BigDecimal qty, BigDecimal totalQty,
                               BigDecimal allocated, boolean last) {
        if (total == null) {
            return null;
        }
        if (last) {
            return total.subtract(allocated);
        }
        return total.multiply(qty).divide(totalQty, 4, RoundingMode.HALF_UP);
    }

    /** 分项是否已经等于期望值：都为 null 视为相同；有值按 0.0001 容差（分项是四位小数） */
    private boolean sameAmount(BigDecimal actual, BigDecimal expected) {
        if (actual == null && expected == null) {
            return true;
        }
        if (actual == null || expected == null) {
            return false;
        }
        return actual.subtract(expected).abs().compareTo(new BigDecimal("0.0001")) < 0;
    }

    /**
     * 把<b>某一条入库流水</b>的金额设成目标值（M59-B 制造费用分摊用，设计 D8）。
     *
     * <p>与 {@link #adjustByWorkOrder} 的区别是「粒度」：这个只动一条流水，供分配明细逐批回调；
     * 起点同样是「流水 cost_amount + 该流水已生效 COST_ADJ 差额」，所以反复分配/反分配不会叠账。
     *
     * @param transId            inv_transaction.id（必须是完工入库 MES_IN）
     * @param targetAmount       这条流水的新目标金额（原目标 + 本批分摊额）
     * @param voucherDate        凭证日期（给历史期间补分配时传期间末日；null = 今天）
     * @return 落库的调整单（差额小于 0.01 时返回 SKIPPED 单，不动账）
     */
    @Transactional
    public InvCostAdjust adjustByInbound(Long transId, BigDecimal targetAmount,
                                         BigDecimal materialCostAmount, BigDecimal laborCostAmount,
                                         BigDecimal overheadCostAmount, LocalDate voucherDate) {
        if (transId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库流水 id 不能为空");
        }
        if (targetAmount == null || targetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "目标金额必须大于 0");
        }
        InvTransaction inbound = transactionMapper.selectById(transId);
        if (inbound == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "入库流水不存在：" + transId);
        }
        if (!"MES_IN".equals(inbound.getTransType())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "只有完工入库流水可以按批重估");
        }
        if (nz(inbound.getQuantity()).signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "入库流水数量异常，无法重估");
        }
        String workOrder = inbound.getBizNo();
        BigDecimal current = nz(inbound.getCostAmount())
                .add(effectiveAdjustments(workOrder).getOrDefault(inbound.getId(), BigDecimal.ZERO));
        BigDecimal delta = targetAmount.subtract(current).setScale(4, RoundingMode.HALF_UP);
        if (delta.abs().compareTo(MIN_DIFF) < 0) {
            String batch = InventoryService.normalizeBatch(inbound.getBatchNo());
            InvStock stock = inventoryService.getStock(inbound.getMaterialId(), inbound.getWarehouseId(), batch);
            BigDecimal onHand = stock == null ? BigDecimal.ZERO
                    : nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
            InvCostAdjust skipped = buildEntity(generateDocNo(), workOrder, inbound, batch, onHand,
                    stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice()),
                    stock == null ? BigDecimal.ZERO : nz(stock.getCostPrice()),
                    current, current, BigDecimal.ZERO, null, "SKIPPED",
                    targetAmount, materialCostAmount, laborCostAmount, overheadCostAmount);
            skipped.setRemark("目标金额与已入账金额一致（差额 < 0.01），未动账");
            adjustMapper.insert(skipped);
            stampBreakdownOnReceipts(List.of(inbound), materialCostAmount, laborCostAmount,
                    overheadCostAmount, targetAmount);
            return skipped;
        }
        BigDecimal onHand = onHandOf(inbound);
        List<InvTransaction> single = List.of(inbound);
        if (onHand.signum() <= 0) {
            // 这批货已经发完：台账金额动不了（M22-B 口径），差额全部是「已实现」，
            // 直接进销售成本（借 6401 / 贷 5002），不因为「在手里 0 件」就把这笔成本丢掉
            InvCostAdjust realized = adjustFullyRealized(inbound, delta, current, workOrder, targetAmount,
                    materialCostAmount, laborCostAmount, overheadCostAmount, voucherDate);
            // M91：这条流水本身也要带分项——货发完了，材料/工费构成一样要能被报表拆出来
            stampBreakdownOnReceipts(single, materialCostAmount, laborCostAmount, overheadCostAmount,
                    targetAmount);
            return realized;
        }
        InvCostAdjust one = adjustOne(inbound, delta, current, workOrder, targetAmount, materialCostAmount,
                laborCostAmount, overheadCostAmount, false, voucherDate);
        if (one == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "按批重估未生成调整单");
        }
        stampBreakdownOnReceipts(single, materialCostAmount, laborCostAmount, overheadCostAmount, targetAmount);
        return one;
    }

    /**
     * 批次已全部发出时的重估：只记「已实现差额」（销售成本），不碰台账。
     * <p>M21-C-1 对「部分已出库」就是这个口径（差额 × 已出库数量进 6401），这里把
     * 「全部已出库」补齐——否则月末分配遇到一个月初就发完的批次会直接抛 30002 把整次分配打回。
     */
    private InvCostAdjust adjustFullyRealized(InvTransaction inbound, BigDecimal delta, BigDecimal currentAmount,
                                              String workOrderNo,
                                              BigDecimal targetAmount, BigDecimal materialCostAmount,
                                              BigDecimal laborCostAmount, BigDecimal overheadCostAmount,
                                              LocalDate voucherDate) {
        BigDecimal quantity = nz(inbound.getQuantity());
        String batch = InventoryService.normalizeBatch(inbound.getBatchNo());
        BigDecimal oldAmount = currentAmount == null ? nz(inbound.getCostAmount()) : currentAmount;
        BigDecimal newAmount = oldAmount.add(delta);
        BigDecimal oldPrice = oldAmount.abs().divide(quantity, 4, RoundingMode.HALF_UP);
        BigDecimal newPrice = newAmount.abs().divide(quantity, 4, RoundingMode.HALF_UP);
        String docNo = generateDocNo();
        InvCostAdjust entity = buildEntity(docNo, workOrderNo, inbound, batch, BigDecimal.ZERO,
                oldPrice, newPrice, oldAmount, newAmount, BigDecimal.ZERO, null, "ADJUSTED",
                targetAmount, materialCostAmount, laborCostAmount, overheadCostAmount);
        entity.setRealizedQty(quantity);
        entity.setRealizedDiffAmount(delta);
        entity.setRemark("成本重估：工单 " + workOrderNo + " 目标成本 "
                + targetAmount.stripTrailingZeros().toPlainString()
                + "（该批已全部出库，差额 " + delta.stripTrailingZeros().toPlainString()
                + " 全部进销售成本）" + breakdown(materialCostAmount, laborCostAmount, overheadCostAmount));
        adjustMapper.insert(entity);
        // 与 M22-B 的流水形状保持一致（数量 0、金额为差额）：effectiveAdjustments 靠它认「这条入库
        // 已经调过多少」，不写这一行，重复分配就会把上一轮的分摊额漏掉（坑 90 同源）。
        //
        // M89：类型必须是 COST_REALIZED 而不是 COST_ADJ——本方法的凭证是「借 6401 / 贷 5002」，
        // 1405 一分没动，台账侧也没有金额载体。写成 COST_ADJ 会让回放把它当成「存货增加」，
        // 台账/回放/总账三本账永远差这一截（真机 33 条 752.1369）。
        // 单据的 trans_id 保持 null：effectiveAdjustments 对「trans_id 非空 + realized_diff_amount ≠ 0」
        // 会额外补加一次，而本方法的流水金额已是全额，补了就是双算（设计 D5）。
        InvTransaction flow = new InvTransaction();
        flow.setMaterialId(inbound.getMaterialId());
        flow.setWarehouseId(inbound.getWarehouseId());
        flow.setBatchNo(batch);
        flow.setTransType("COST_REALIZED");
        flow.setBizType("MES_WORK_ORDER");
        flow.setBizId(inbound.getId());
        flow.setBizNo(workOrderNo);
        flow.setQuantity(BigDecimal.ZERO);
        flow.setCostAmount(delta);
        flow.setBalanceQty(BigDecimal.ZERO);
        flow.setStockStatus(InventoryService.STATUS_UNRESTRICTED);
        flow.setTransTime(java.time.LocalDateTime.now());
        flow.setRemark("已全部出库批次的重估差额：差额全部进销售成本");
        transactionMapper.insert(flow);
        CostAdjustVoucherPort voucherPort = voucherPortProvider.getIfAvailable();
        if (voucherPort != null) {
            voucherPort.postCostAdjust(new CostAdjustVoucherPort.CostAdjustVoucher(entity.getId(), docNo,
                    workOrderNo, voucherDate == null ? LocalDate.now() : voucherDate,
                    BigDecimal.ZERO, delta));
        }
        return entity;
    }

    /**
     * 把一条入库流水的金额加上 {@code delta}，落一张成本调整单并记账。{@code delta} 为 0 时返回 null。
     *
     * @param sharedTarget 多批分摊时单据上的目标金额仍是「工单目标」，本批分摊额进备注
     */
    private InvCostAdjust adjustOne(InvTransaction inbound, BigDecimal delta, BigDecimal currentAmount,
                                    String workOrderNo,
                                    BigDecimal targetAmount, BigDecimal materialCostAmount,
                                    BigDecimal laborCostAmount, BigDecimal overheadCostAmount,
                                    boolean sharedTarget, LocalDate voucherDate) {
        String batch = InventoryService.normalizeBatch(inbound.getBatchNo());
        BigDecimal onHand = onHandOf(inbound);

        BigDecimal quantity = nz(inbound.getQuantity());
        // 原金额必须是「当前生效金额」= cost_amount + 该流水已生效的重估差额。用裸 cost_amount 会让
        // 反分配算错：本轮 delta 是相对 current 算的，再拿裸 cost_amount 当起点，等于把上一轮
        // 已调过的金额又减一次（M59-B 反分配首轮 3 例红就是这里）
        BigDecimal oldAmount = currentAmount == null ? nz(inbound.getCostAmount()) : currentAmount;
        BigDecimal newAmount = oldAmount.add(delta);
        BigDecimal inboundUnitPrice = oldAmount.abs().divide(quantity, 4, RoundingMode.HALF_UP);
        BigDecimal newPrice = newAmount.abs().divide(quantity, 4, RoundingMode.HALF_UP);
        // M22-C：金额是「材料 + 人工 + 费用」的制造成本合计，文案不再写「材料成本」，
        // 否则人工重估后单据上仍写着材料，对账时会误判成「人工没进去」
        String remark = "成本重估：工单 " + workOrderNo + " 目标成本 "
                + targetAmount.stripTrailingZeros().toPlainString()
                + breakdown(materialCostAmount, laborCostAmount, overheadCostAmount);
        if (sharedTarget) {
            remark = "成本重估：工单 " + workOrderNo + " 目标成本 "
                    + targetAmount.stripTrailingZeros().toPlainString()
                    + "（多批入库按数量分摊，本批 " + delta.stripTrailingZeros().toPlainString() + "）"
                    + breakdown(materialCostAmount, laborCostAmount, overheadCostAmount);
        }
        CostAdjustResult result = inventoryService.adjustCost(inbound.getMaterialId(), inbound.getWarehouseId(),
                batch, quantity, inboundUnitPrice, newPrice,
                "COST_ADJ", "MES_WORK_ORDER", inbound.getId(), workOrderNo, remark);

        // M21-C-1：本单入库后可能已经发出去一部分。库存只调在手那部分（M22-B 口径），
        // 已出库部分的差额不是不存在——货已卖、成本按旧价结转，要在当期补进销售成本
        BigDecimal realizedQty = quantity.subtract(nz(result.getRevaluedQty())).max(BigDecimal.ZERO);
        BigDecimal realizedDiff = nz(result.getNewPrice()).subtract(nz(result.getOldPrice()))
                .multiply(realizedQty).setScale(4, RoundingMode.HALF_UP);

        String docNo = generateDocNo();
        InvCostAdjust entity = buildEntity(docNo, workOrderNo, inbound, batch, result.getRevaluedQty(),
                result.getOldPrice(), result.getNewPrice(), result.getOldAmount(), result.getNewAmount(),
                result.getDiffAmount(), result.getTransId(), "ADJUSTED",
                targetAmount, materialCostAmount, laborCostAmount, overheadCostAmount);
        entity.setRealizedQty(realizedQty);
        entity.setRealizedDiffAmount(realizedDiff);
        entity.setRemark(remark + "（原 " + result.getOldAmount().stripTrailingZeros().toPlainString()
                + "，差 " + result.getDiffAmount().stripTrailingZeros().toPlainString()
                + (realizedQty.signum() > 0
                    ? "；已出库 " + realizedQty.stripTrailingZeros().toPlainString()
                      + " 件差 " + realizedDiff.stripTrailingZeros().toPlainString() : "")
                + "）");
        adjustMapper.insert(entity);
        // M130：把「已实现」那半截也落成流水。此前它只写在单据字段上，凭证记的是
        // diff + realized 全额，流水只有 adjustCost 写的那笔在手差额 → 每跑一次结转就造一批
        // 「漏已实现流水」的缺口（真机 2026-12 结转后新长 13 张 −18.5461，M129 补的 71 张同源）。
        // biz_id 必须指向**完工入库流水**（闸门 SQL 认这个，AGENTS 坑 228）；
        // biz_no 用本单重估单号（M129 对照按「biz_no = 重估单号」判这条已实现流水是否已落）。
        if (realizedDiff.signum() != 0) {
            InvTransaction realizedFlow = new InvTransaction();
            realizedFlow.setMaterialId(inbound.getMaterialId());
            realizedFlow.setWarehouseId(inbound.getWarehouseId());
            realizedFlow.setBatchNo(batch);
            realizedFlow.setTransType("COST_REALIZED");
            realizedFlow.setBizType("MES_WORK_ORDER");
            realizedFlow.setBizId(inbound.getId());
            realizedFlow.setBizNo(docNo);
            realizedFlow.setQuantity(BigDecimal.ZERO);
            realizedFlow.setCostAmount(realizedDiff);
            realizedFlow.setBalanceQty(BigDecimal.ZERO);
            realizedFlow.setStockStatus(InventoryService.STATUS_UNRESTRICTED);
            // 单据日期，不用 now()：给历史期间补重估时 now() 会把差额落到当月（坑 77 同源）
            realizedFlow.setTransTime(voucherDate == null
                    ? java.time.LocalDateTime.now() : voucherDate.atStartOfDay());
            realizedFlow.setRemark("已出库部分的重估差额：差额进销售成本（重估单 " + docNo + "）");
            transactionMapper.insert(realizedFlow);
        }
        // 存货与总账对齐：失败即整单回滚（宁可让 MES 重估失败，也不留「存货动了、总账没动」）
        CostAdjustVoucherPort voucherPort = voucherPortProvider.getIfAvailable();
        if (voucherPort != null) {
            voucherPort.postCostAdjust(new CostAdjustVoucherPort.CostAdjustVoucher(entity.getId(), docNo,
                    workOrderNo, voucherDate == null ? LocalDate.now() : voucherDate,
                    result.getDiffAmount(), realizedDiff));
        }
        return entity;
    }

    /**
     * 该工单每条入库流水上已生效的重估差额累计，key = 入库流水 id。
     *
     * <p>取数走重估流水（{@code COST_ADJ} / {@code COST_REALIZED}）按 {@code biz_id} 分组，不走
     * {@code inv_cost_adjust.trans_id}——那一列存的是「调整流水自己的 id」（见实体注释），
     * 拿它去匹配入库流水 id 永远匹配不上，于是「重估过一次的工单再重估」会把上一轮差额漏掉
     * （真机 CA-001 就是这样被漏的）。
     *
     * <p><b>两类流水都要认（M89）</b>：{@code COST_ADJ} 记「在库差额」、{@code COST_REALIZED}
     * 记「已实现差额」，两者相加才是这条入库流水金额的完整变动。只认前者会让「批次已发完」
     * 的重估在下一轮被整笔漏掉。
     *
     * <p><b>还要补「已销部分」（M87）</b>：流水 {@code cost_amount} 在两条写路径上口径不同——
     * {@link #adjustFullyRealized}（批次已发完）写的是<b>净额</b>，{@link #adjustOne}（还有在手）
     * 走的是 {@code InventoryService.adjustCost}，只写<b>在手那部分</b>，已销差额只进凭证。
     * 少了这半截，「当前生效金额」就偏大，反做结转会只反在库部分：真机 M87 结转 1081.55、
     * 反做只回 967.39，缺口 114.16 全在这里。
     *
     * <p>补法上不能一律加 {@code realized_diff_amount}——{@code adjustFullyRealized} 的净额已经在
     * 流水里了，再加就重复。区分办法是 {@code trans_id}：只有 {@code adjustFullyRealized} 不回写
     * （它压根没有「调整自己的流水」以外要记录的关系），{@code adjustOne} 会回写。
     * 所以补的集合 = 「{@code trans_id} 非空的重估单」的 {@code realized_diff_amount}。
     */
    /**
     * 该工单每条入库流水上已生效的重估差额累计，key = 入库流水 id。
     *
     * <p><b>M130：改成纯流水口径</b>——先取该工单的完工入库流水 id，再按 {@code biz_id} 汇总
     * {@code COST_ADJ} + {@code COST_REALIZED}。此前按 {@code biz_no = 工单号} 选流水，再拿
     * 「{@code trans_id} 非空 + {@code realized_diff_amount ≠ 0}」的单据补 realized 那半截，
     * 两处拼数：① 与仓库里另两份副本（{@code CostVarianceCloseService} / {@code OverheadService}）
     * 口径不一致；② M129 补的流水 {@code biz_no} 是重估单号（不是工单号），按工单号筛根本选不到；
     * ③ 补丁本身在「写路径已补流水」之后会双算。现在唯一来源就是流水。
     */
    private Map<Long, BigDecimal> effectiveAdjustments(String workOrderNo) {
        Map<Long, BigDecimal> map = new HashMap<>();
        if (workOrderNo == null || workOrderNo.isBlank()) {
            return map;
        }
        List<Long> inboundIds = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                        .select(InvTransaction::getId)
                        .eq(InvTransaction::getTransType, "MES_IN")
                        .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                        .eq(InvTransaction::getBizNo, workOrderNo.trim()))
                .stream().map(InvTransaction::getId).toList();
        if (inboundIds.isEmpty()) {
            return map;
        }
        List<InvTransaction> adjs = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .in(InvTransaction::getTransType, "COST_ADJ", "COST_REALIZED")
                .in(InvTransaction::getBizId, inboundIds));
        for (InvTransaction adj : adjs) {
            if (adj.getBizId() != null) {
                map.merge(adj.getBizId(), nz(adj.getCostAmount()), BigDecimal::add);
            }
        }
        return map;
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
                                      Long transId, String status,
                                      BigDecimal targetAmount, BigDecimal materialCostAmount,
                                      BigDecimal laborCostAmount, BigDecimal overheadCostAmount) {
        InvCostAdjust entity = new InvCostAdjust();
        entity.setDocNo(docNo);
        entity.setWorkOrderNo(workOrderNo.trim());
        entity.setMaterialId(inbound.getMaterialId());
        entity.setWarehouseId(inbound.getWarehouseId());
        entity.setBatchNo(batch);
        entity.setQuantity(inbound.getQuantity());
        entity.setTargetAmount(targetAmount);
        entity.setMaterialCostAmount(materialCostAmount);
        entity.setLaborCostAmount(laborCostAmount);
        entity.setOverheadCostAmount(overheadCostAmount);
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
                .realizedQty(entity.getRealizedQty())
                .realizedDiffAmount(entity.getRealizedDiffAmount())
                .oldPrice(entity.getOldPrice())
                .newPrice(entity.getNewPrice())
                .oldAmount(entity.getOldAmount())
                .newAmount(entity.getNewAmount())
                .diffAmount(entity.getDiffAmount())
                .targetAmount(entity.getTargetAmount())
                .materialCostAmount(entity.getMaterialCostAmount())
                .laborCostAmount(entity.getLaborCostAmount())
                .overheadCostAmount(entity.getOverheadCostAmount())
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

    /**
     * 「（材料 3.2 + 人工 80 + 费用 16）」：有分项才写，全空时返回空串。
     * 明细只是留痕，不参与计算——但单据上得能看出这笔总额是怎么来的。
     */
    private static String breakdown(BigDecimal material, BigDecimal labor, BigDecimal overhead) {
        StringBuilder sb = new StringBuilder();
        if (material != null) {
            sb.append("材料 ").append(material.stripTrailingZeros().toPlainString());
        }
        if (labor != null) {
            sb.append(sb.length() == 0 ? "" : " + ").append("人工 ").append(labor.stripTrailingZeros().toPlainString());
        }
        if (overhead != null) {
            sb.append(sb.length() == 0 ? "" : " + ").append("费用 ").append(overhead.stripTrailingZeros().toPlainString());
        }
        return sb.length() == 0 ? "" : "（" + sb + "）";
    }

    /**
     * 该入库流水所在批次的在手量（非限制 + 质检 + 冻结）；台账行不存在时为 0。
     *
     * <p>三条重估入口（按工单分摊 / 按批 / 重估单笔）共用它判「这批货还在不在手里」——
     * 在手 0 与在手的处理是两条完全不同的账务路径（已实现 vs 在库），判断口径必须一处。
     */
    private BigDecimal onHandOf(InvTransaction inbound) {
        InvStock stock = inventoryService.getStock(inbound.getMaterialId(), inbound.getWarehouseId(),
                InventoryService.normalizeBatch(inbound.getBatchNo()));
        return stock == null ? BigDecimal.ZERO
                : nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
