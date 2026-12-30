package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.dto.BatchOutflow;
import com.yichen.inventory.entity.InvTransaction;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface InvTransactionMapper extends BaseMapper<InvTransaction> {

    /**
     * 某业务单据（出库方向）实际动到的批次汇总（M44）。
     *
     * <p>出库流水 {@code quantity} 是负数、{@code cost_amount} 是正数，这里 {@code -SUM(quantity)}
     * 统一成正数口径。按「先进先出顺序」返回（{@code MIN(id)}），因为摊分尾差要给最后一批。</p>
     */
    @Select("SELECT batch_no AS batchNo, -SUM(quantity) AS quantity, SUM(cost_amount) AS costAmount "
            + "FROM inv_transaction "
            + "WHERE deleted = FALSE AND biz_type = #{bizType} AND biz_id = #{bizId} "
            + "  AND material_id = #{materialId} AND quantity < 0 "
            + "GROUP BY batch_no ORDER BY MIN(id)")
    List<BatchOutflow> selectOutboundBatches(@Param("bizType") String bizType,
                                             @Param("bizId") Long bizId,
                                             @Param("materialId") Long materialId);

    /**
     * 完工入库流水里「本该拆到 5002」的工费段合计（M127，口径与 M126 报表逐字一致）。
     *
     * <p><b>这段 SQL 在 {@code yichen-erp-report} 的 {@code ProductionCostSummaryMapper#selectReceiptFeeSegment}
     * 有一份一模一样的</b>——两个模块不能互相依赖，只能各写一份。改任何一边都必须同步改另一边，
     * 否则「结转闸门说余额可信」而「报表说不可信」会在同一个页面上互相打脸。
     *
     * <p>拆行规则与 {@code ProductionVoucherPoster#materialPart} 同构：材料额取
     * {@code min(materialCost, |cost|)}（材料额缺失或 ≤0 时整额算材料、工费段为 0）。
     */
    @Select("SELECT COALESCE(SUM("
            + "ABS(COALESCE(cost_amount, 0)) "
            + "- CASE WHEN COALESCE(material_cost_amount, 0) > 0 "
            + "       THEN LEAST(COALESCE(material_cost_amount, 0), ABS(COALESCE(cost_amount, 0))) "
            + "       ELSE ABS(COALESCE(cost_amount, 0)) END"
            + "), 0) "
            + "FROM inv_transaction "
            + "WHERE deleted = FALSE AND trans_type = 'MES_IN' AND biz_type = 'MES_WORK_ORDER' "
            + "  AND source_biz_no IS NULL AND trans_time < #{to}")
    BigDecimal selectReceiptFeeSegmentUntil(@Param("to") LocalDateTime to);

    /**
     * 完工成本重估流水「截至某时点」的累计金额（M127，口径与
     * {@code ProductionCostSummaryMapper#selectReceiptRevaluationBefore} 逐字一致）。
     *
     * <p>只算挂在完工入库流水上的重估（{@code biz_id} 指向 {@code MES_IN + MES_WORK_ORDER}）：
     * 挂在领料或其他业务上的重估不动 5002。
     */
    @Select("SELECT COALESCE(SUM(a.cost_amount), 0) "
            + "FROM inv_transaction a "
            + "WHERE a.deleted = FALSE AND a.trans_type IN ('COST_ADJ', 'COST_REALIZED') "
            + "  AND a.trans_time < #{to} "
            + "  AND a.biz_id IN (SELECT i.id FROM inv_transaction i "
            + "                   WHERE i.deleted = FALSE AND i.trans_type = 'MES_IN' "
            + "                     AND i.biz_type = 'MES_WORK_ORDER')")
    BigDecimal selectReceiptRevaluationUntil(@Param("to") LocalDateTime to);
}
