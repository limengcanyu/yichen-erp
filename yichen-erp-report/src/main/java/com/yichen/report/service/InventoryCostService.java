package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.service.StockOpeningService;
import com.yichen.report.dto.CostLedgerLine;
import com.yichen.report.dto.CostLedgerResponse;
import com.yichen.report.dto.ValuationResponse;
import com.yichen.report.dto.ValuationRow;
import com.yichen.report.mapper.InventoryCostMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 存货成本报表（M40，见 docs/inventory-cost-ledger-design.md）。
 *
 * <p>只读服务：不建表、不落快照、不改库存。数量与金额全部由 {@code inv_transaction} 回放得出，
 * 台账（{@code inv_stock}）与总账（1405）只用于对账告警。
 *
 * <p>两条最容易改坏的口径：
 * <ol>
 *   <li>结存必须从期初逐笔累加，**不读 {@code inv_transaction.balance_qty}**——该列有三种语义
 *       （入库写「该状态结存」、盘点写「非限制结存」、成本重估写「三状态总量」），拿它当结存列必错。</li>
 *   <li>估值表的金额对账是三元：{@code variance = 1405 余额 − 期初 1405 − 流水回放金额}。
 *       期初余额是凭证不是库存变动，漏了第二项，任何录过期初的账套都会永远显示不平。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryCostService {

    /** 存货科目 */
    /**
     * 存货科目：<b>一组</b>，不是 1405 一个。
     *
     * <p>M53 起 {@code 1403 原材料} 与 {@code 1405 库存商品} 并存，而 MES 清单生产本就要求
     * 原材料与库存商品分开挂。只认 1405 的后果是：原材料一旦记在 1403，估值表就显示「账实不符」，
     * 而差异恰好等于 1403 余额（AGENTS.md 坑 66）。
     *
     * <p>常量放在 finance 的 {@code StockOpeningGlAdapter} 里，report 与 inventory 共用同一来源。
     */
    private static final java.util.Set<String> STOCK_SUBJECTS =
            com.yichen.finance.service.StockOpeningGlAdapter.STOCK_SUBJECTS;
    /** 期初余额凭证的业务类型（M34） */
    private static final String BIZ_TYPE_OPENING = "OPENING";
    private static final String VOUCHER_POSTED = "POSTED";
    /** 单页明细上限：超了让人缩小区间，而不是返回一个卡死浏览器的响应 */
    private static final int MAX_LINES = 5000;
    /** 默认区间长度（天），与周转报表一致 */
    private static final int DEFAULT_DAYS = 89;

    private final InventoryCostMapper costMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InvStockMapper stockMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper voucherLineMapper;
    private final FinanceService financeService;

    /** 流水类型中文名。新增 trans_type 未登记时回落显示原码，不报错。 */
    private static final Map<String, String> TRANS_TYPE_NAMES = new HashMap<>();

    static {
        TRANS_TYPE_NAMES.put("PUR_IN", "采购入库");
        TRANS_TYPE_NAMES.put("PUR_RETURN", "采购退货");
        TRANS_TYPE_NAMES.put("MES_IN", "完工入库");
        TRANS_TYPE_NAMES.put("MES_ISSUE", "领料出库");
        TRANS_TYPE_NAMES.put("PUR_RET", "采购退货");
        TRANS_TYPE_NAMES.put("SALE_OUT", "销售出库");
        TRANS_TYPE_NAMES.put("SALE_RET", "销售退货");
        TRANS_TYPE_NAMES.put("CHECK_IN", "盘盈");
        TRANS_TYPE_NAMES.put("CHECK_OUT", "盘亏");
        TRANS_TYPE_NAMES.put("MES_OUT", "领料出库");
        // OTHER_IN / OTHER_OUT 目前只由「库存手动修正」写入（InventoryController.adjust），
        // 所以直接叫修正增/减；真出现别的来源再拆细（M42）
        // M54 库存期初：它不计入 bookedAmount（期初由期初凭证承担），
        // 但明细账里必须显示成「期初入库」，否则用户看到的是原始码 OPENING_IN（坑 39）
        TRANS_TYPE_NAMES.put(StockOpeningService.TRANS_TYPE, "期初入库");
        TRANS_TYPE_NAMES.put("OTHER_IN", "库存修正增");
        TRANS_TYPE_NAMES.put("OTHER_OUT", "库存修正减");
        // 成本重估的真实写入值是 COST_ADJ（InvCostAdjustService），ADJUSTED 只是历史笔误，两个都要认
        TRANS_TYPE_NAMES.put("COST_ADJ", "成本重估");
        TRANS_TYPE_NAMES.put("ADJUSTED", "成本重估");
        TRANS_TYPE_NAMES.put("INV_TRANSFER", "仓间调拨");
        TRANS_TYPE_NAMES.put("TRANSFER_IN", "调拨入库");
        TRANS_TYPE_NAMES.put("TRANSFER_OUT", "调拨出库");
        TRANS_TYPE_NAMES.put("MANUAL_ADJUST", "手工调整");
        // 库存状态转移：成对 ±quantity，结存总额不变，只是“货从哪个状态搬到哪个状态”
        TRANS_TYPE_NAMES.put("UN_TO_QC", "非限制转质检");
        TRANS_TYPE_NAMES.put("QC_TO_UN", "质检转非限制");
        TRANS_TYPE_NAMES.put("UN_TO_BLOCK", "非限制转冻结");
        TRANS_TYPE_NAMES.put("BLOCK_TO_UN", "冻结转非限制");
        TRANS_TYPE_NAMES.put("QC_TO_BLOCK", "质检转冻结");
        TRANS_TYPE_NAMES.put("BLOCK_TO_QC", "冻结转质检");
    }

    // ------------------------------------------------------------------ 成本明细账

    /**
     * 数量金额式明细账：期初 → 逐笔（含结存）→ 期末，并附台账对账差。
     *
     * @param warehouseId 可空；为空时按该物料所有仓库合并
     * @param batchNo     可空；为空时按该物料所有批次合并
     */
    public CostLedgerResponse costLedger(Long materialId, Long warehouseId, String batchNo,
                                         LocalDate from, LocalDate to) {
        if (materialId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不能为空");
        }
        LocalDate end = to == null ? LocalDate.now() : to;
        LocalDate start = from == null ? end.minusDays(DEFAULT_DAYS) : from;
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        BaseMaterial material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "物料不存在");
        }
        String batch = StringUtils.hasText(batchNo) ? batchNo.trim() : null;

        LocalDateTime fromTime = start.atStartOfDay();
        LocalDateTime toTime = end.plusDays(1).atStartOfDay();

        InventoryCostMapper.OpeningRow opening = costMapper.selectOpening(materialId, warehouseId, batch, fromTime);
        BigDecimal balanceQty = nz(opening == null ? null : opening.getQty());
        BigDecimal balanceAmount = scale(nz(opening == null ? null : opening.getAmount()));

        List<InventoryCostMapper.TxRow> rows = costMapper.selectLines(
                materialId, warehouseId, batch, fromTime, toTime, MAX_LINES + 1);
        if (rows.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "区间内流水超过 " + MAX_LINES + " 行，请缩小日期范围或指定仓库/批次");
        }

        List<CostLedgerLine> lines = new ArrayList<>(rows.size());
        for (InventoryCostMapper.TxRow row : rows) {
            BigDecimal qty = nz(row.getQuantity());
            BigDecimal rawAmount = nz(row.getCostAmount());
            // 方向：正入负出；数量为 0（成本重估）按差额原符号累加
            BigDecimal signedAmount = qty.signum() > 0 ? rawAmount
                    : qty.signum() < 0 ? rawAmount.negate()
                    : rawAmount;
            balanceQty = balanceQty.add(qty);
            balanceAmount = balanceAmount.add(signedAmount);

            CostLedgerLine line = new CostLedgerLine();
            line.setTransId(row.getId());
            line.setTransTime(row.getTransTime());
            line.setDocNo(row.getDocNo());
            line.setTransType(row.getTransType());
            line.setTransTypeName(TRANS_TYPE_NAMES.getOrDefault(row.getTransType(), row.getTransType()));
            line.setBizType(row.getBizType());
            line.setBizNo(row.getBizNo());
            line.setQuantity(scale(qty));
            line.setAbsQty(scale(qty.abs()));
            line.setDirection(qty.signum() > 0 ? "IN" : qty.signum() < 0 ? "OUT" : "ADJUST");
            line.setCostAmount(scale(signedAmount));
            line.setUnitCost(divideExact(rawAmount.abs(), qty.abs()));
            line.setBalanceQty(scale(balanceQty));
            line.setBalanceAmount(scale(balanceAmount));
            line.setBalanceUnitCost(divideExact(balanceAmount, balanceQty));
            line.setStockStatus(row.getStockStatus());
            line.setQualityStatus(row.getQualityStatus());
            line.setRemark(row.getRemark());
            lines.add(line);
        }

        CostLedgerResponse resp = new CostLedgerResponse();
        resp.setMaterialId(materialId);
        resp.setMaterialCode(material.getCode());
        resp.setMaterialName(material.getName());
        resp.setUnit(material.getUnit());
        resp.setFrom(start);
        resp.setTo(end);
        resp.setWarehouseId(warehouseId);
        resp.setWarehouseName(warehouseNameOf(warehouseId));
        resp.setBatchNo(batch);
        resp.setOpeningQty(scale(nz(opening == null ? null : opening.getQty())));
        resp.setOpeningAmount(scale(nz(opening == null ? null : opening.getAmount())));
        resp.setLines(lines);
        resp.setClosingQty(scale(balanceQty));
        resp.setClosingAmount(scale(balanceAmount));
        resp.setLineCount(lines.size());
        resp.setNote("成本重估行不动物量、只调金额（方向 ADJUST，单价为空）");

        // 同维度台账实时结存，供对账
        BigDecimal[] stock = stockTotals(materialId, warehouseId, batch);
        resp.setStockQty(scale(stock[0]));
        resp.setStockAmount(scale(stock[1]));
        resp.setQtyDiff(scale(balanceQty.subtract(stock[0])));
        resp.setAmountDiff(scale(balanceAmount.subtract(stock[1])));
        return resp;
    }

    // ------------------------------------------------------------------ 结存估值表

    /**
     * 截至 asOf 的结存估值（物料 × 仓库 × 批次），并与存货科目余额对账。
     *
     * <p>全部走流水回放，不读 {@code inv_stock} 实时表——否则「今天查」与「明天查昨天」是两套口径。
     */
    public ValuationResponse valuation(LocalDate asOf, Long warehouseId, Long materialId) {
        LocalDate date = asOf == null ? LocalDate.now() : asOf;
        LocalDateTime toTime = date.plusDays(1).atStartOfDay();

        List<InventoryCostMapper.ValuationAggRow> aggs = costMapper.selectValuation(toTime, warehouseId, materialId);

        Set<Long> materialIds = new LinkedHashSet<>();
        Set<Long> warehouseIds = new LinkedHashSet<>();
        for (InventoryCostMapper.ValuationAggRow agg : aggs) {
            materialIds.add(agg.getMaterialId());
            warehouseIds.add(agg.getWarehouseId());
        }
        Map<Long, BaseMaterial> materials = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, Function.identity(), (a, b) -> a));
        Map<Long, BaseWarehouse> warehouses = warehouseIds.isEmpty() ? Map.of()
                : warehouseMapper.selectBatchIds(warehouseIds).stream()
                .collect(Collectors.toMap(BaseWarehouse::getId, Function.identity(), (a, b) -> a));

        List<ValuationRow> rows = new ArrayList<>(aggs.size());
        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        BigDecimal bookedAmount = BigDecimal.ZERO;
        BigDecimal openingInvAmount = BigDecimal.ZERO;
        Set<Long> countedMaterials = new LinkedHashSet<>();
        for (InventoryCostMapper.ValuationAggRow agg : aggs) {
            BigDecimal totalQtyOfLine = nz(agg.getTotalQty());
            BigDecimal amount = scale(nz(agg.getAmount()));
            // 汇总一律全量（含已发完批次），只把 qty=0 的行挡在表格外。
            // 若这里跟着 continue 一起跳过，已发完批次里的历史差异（booked 有、amount 抵成 0）
            // 会让 totalAmount 与 bookedAmount 口径错位，恒等式右端凭空多出一截。
            totalQty = totalQty.add(totalQtyOfLine);
            totalAmount = totalAmount.add(amount);
            bookedAmount = bookedAmount.add(nz(agg.getBookedAmount()));
            openingInvAmount = openingInvAmount.add(nz(agg.getOpeningAmount()));
            if (totalQtyOfLine.signum() == 0) {
                continue;
            }
            BaseMaterial material = materials.get(agg.getMaterialId());
            BaseWarehouse warehouse = warehouses.get(agg.getWarehouseId());

            ValuationRow row = new ValuationRow();
            row.setMaterialId(agg.getMaterialId());
            row.setMaterialCode(material == null ? "N/A" : material.getCode());
            row.setMaterialName(material == null ? "已删除物料" : material.getName());
            row.setSpec(material == null ? null : material.getSpec());
            row.setUnit(material == null ? null : material.getUnit());
            row.setCategory(material == null ? null : material.getCategory());
            row.setWarehouseId(agg.getWarehouseId());
            row.setWarehouseCode(warehouse == null ? null : warehouse.getCode());
            row.setWarehouseName(warehouse == null ? "已删除仓库" : warehouse.getName());
            row.setBatchNo(agg.getBatchNo());
            row.setQty(scale(nz(agg.getQty())));
            row.setQcQty(scale(nz(agg.getQcQty())));
            row.setBlockedQty(scale(nz(agg.getBlockedQty())));
            row.setTotalQty(scale(totalQtyOfLine));
            row.setUnitCost(divideExact(amount, totalQtyOfLine));
            row.setAmount(amount);
            rows.add(row);

            countedMaterials.add(agg.getMaterialId());
        }

        // 对账：1405 余额 −（期初 1405）− 流水回放金额。全口径必然含「未进总账的业务」，所以再拆出
        // bookedVariance 作为真正要对账的差异——否则 MES 生产、盘点、库存修正的金额会一直把报表压成「不平」。
        BigDecimal glAmount = scale(glBalance(date));
        BigDecimal openingGlAmount = scale(openingGlBalance(date));
        // 期初库存（M54）两侧都要扣：总账那侧是期初凭证（openingGlAmount），库存这侧是
        // OPENING_IN 流水（openingInvAmount）。只扣一侧会把期初金额报成「不平」或「未记账」。
        BigDecimal openingScaled = scale(openingInvAmount);
        BigDecimal businessAmount = scale(totalAmount.subtract(openingInvAmount));
        BigDecimal variance = scale(glAmount.subtract(openingGlAmount).subtract(businessAmount));
        BigDecimal bookedScaled = scale(bookedAmount);
        BigDecimal bookedVariance = scale(glAmount.subtract(openingGlAmount).subtract(bookedScaled));

        ValuationResponse resp = new ValuationResponse();
        resp.setAsOf(date);
        resp.setRows(rows);
        resp.setMaterialCount(countedMaterials.size());
        resp.setLineCount(rows.size());
        resp.setTotalQty(scale(totalQty));
        resp.setTotalAmount(scale(totalAmount));
        resp.setBookedAmount(bookedScaled);
        // 「未记账」只对<b>本期业务</b>有意义：期初库存由期初凭证承担，不属于漏账
        resp.setUnbookedAmount(scale(businessAmount.subtract(bookedAmount)));
        resp.setOpeningInvAmount(openingScaled);
        resp.setGlAmount(glAmount);
        resp.setOpeningGlAmount(openingGlAmount);
        resp.setVariance(variance);
        resp.setBookedVariance(bookedVariance);
        resp.setBalanced(bookedVariance.signum() == 0);
        resp.setNote("对账口径：1405 余额 − 期初 1405 − 已记账业务金额 = 真正差异。"
                + "MES 完工入库/领料出库、盘点盈亏、手工库存修正目前不进总账，单列为「未记账业务」，"
                + "不计入对账判定；真正差异非 0 常见于期初库存未录、手工凭证直接调整 1405、重估金额与凭证不一致、舍入");
        return resp;
    }

    // ------------------------------------------------------------------ 内部

    /** 1405 截至 asOf 的总账余额（只算 POSTED 凭证） */
    private BigDecimal glBalance(LocalDate asOf) {
        List<SubjectBalanceRow> rows = financeService.subjectBalance(null, asOf);
        BigDecimal total = BigDecimal.ZERO;
        for (SubjectBalanceRow row : rows) {
            if (row.getSubjectCode() != null && STOCK_SUBJECTS.contains(row.getSubjectCode())
                    && row.getBalance() != null) {
                total = total.add(row.getBalance());
            }
        }
        return total;
    }

    /**
     * 期初凭证（OPENING）里存货科目（1403 + 1405）的净额，截至 asOf。
     *
     * <p>期初余额是凭证不是库存变动，必须单列进对账恒等式（§5.2）。{@code bizId=0} 是账套级哨兵（M34），
     * 一个账套一张；若历史上录过多张则求和，仍然正确。
     */
    private BigDecimal openingGlBalance(LocalDate asOf) {
        List<FinVoucher> vouchers = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, BIZ_TYPE_OPENING)
                .eq(FinVoucher::getStatus, VOUCHER_POSTED)
                .le(FinVoucher::getVoucherDate, asOf));
        if (vouchers.isEmpty()) {
            return BigDecimal.ZERO;
        }
        List<Long> ids = vouchers.stream().map(FinVoucher::getId).toList();
        List<FinVoucherLine> lines = voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .in(FinVoucherLine::getVoucherId, ids)
                .in(FinVoucherLine::getSubjectCode, STOCK_SUBJECTS));
        BigDecimal net = BigDecimal.ZERO;
        for (FinVoucherLine line : lines) {
            net = net.add(nz(line.getDebitAmount())).subtract(nz(line.getCreditAmount()));
        }
        return net;
    }

    /** 同维度台账结存：[三状态数量合计, 三状态量 × 成本单价合计] */
    private BigDecimal[] stockTotals(Long materialId, Long warehouseId, String batchNo) {
        List<InvStock> stocks = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(warehouseId != null, InvStock::getWarehouseId, warehouseId)
                .eq(batchNo != null, InvStock::getBatchNo, batchNo));
        BigDecimal qty = BigDecimal.ZERO;
        BigDecimal amount = BigDecimal.ZERO;
        for (InvStock stock : stocks) {
            BigDecimal lineQty = nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
            qty = qty.add(lineQty);
            amount = amount.add(lineQty.multiply(nz(stock.getCostPrice())));
        }
        return new BigDecimal[]{qty, amount};
    }

    private String warehouseNameOf(Long warehouseId) {
        if (warehouseId == null) {
            return null;
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(warehouseId);
        return warehouse == null ? "已删除仓库" : warehouse.getName();
    }

    /** 除不尽的场景一律返回 null（数量 0），不返回 0 —— 0 会被读成「0 元」 */
    private static BigDecimal divideExact(BigDecimal amount, BigDecimal qty) {
        if (qty == null || qty.signum() == 0 || amount == null) {
            return null;
        }
        return amount.divide(qty, 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal scale(BigDecimal value) {
        return nz(value).setScale(4, RoundingMode.HALF_UP);
    }
}
