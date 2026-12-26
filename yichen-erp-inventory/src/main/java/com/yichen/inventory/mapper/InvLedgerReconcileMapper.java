package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvLedgerReconcile;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 台账核对取数（M88）。
 *
 * <p>刻意<b>不复用</b> {@code InventoryCostMapper.selectValuation}：
 * <ul>
 *   <li>它按裸 {@code GROUP BY t.batch_no} 分组、不做归一化——真机当前 0 条空 batch 所以结果相同，
 *       但 {@code batch_no = NULL} 会自成一组、与台账的 {@code 'DEFAULT'} 行错位（设计 D1）；</li>
 *   <li>它不返回逐状态数量（只有 {@code qty/qc_qty/blocked_qty} 的金额侧），而这里需要「台账三列 ↔ 回放三列」
 *       一一对应才能判 {@code STATUS_MISMATCH}（D2）。</li>
 * </ul>
 * 两个 mapper 各自可独立测试；改动时要与 M40 的 {@code SIGNED_AMOUNT} 口径同步维护。
 *
 * <p><b>本接口的 SQL 不用 {@code <script>}</b>，所以比较符直接写 {@code >} / {@code <}，
 * 不要抄 {@code InventoryCostMapper} 里的 {@code &gt;} 实体（那是给 XML 解析用的，在这里会原样发给 JDBC 报错）。
 */
@Mapper
public interface InvLedgerReconcileMapper extends BaseMapper<InvLedgerReconcile> {

    /**
     * 带符号金额：入 +、出 −、调金额按原符号（与 M40 {@code SIGNED_AMOUNT} 同口径）。
     *
     * <p><b>只进损益的类型（{@code COST_REALIZED}）记 0</b>（M89）：它的凭证没有 1405 分录，
     * 台账侧也没有金额载体。不归零会让本核对工具把「钱其实早就进了损益」的那部分当成台账差额，
     * 反复报 `AMOUNT_ONLY` 且永远修不平（真机 752.1369）。本表达式与 {@code InventoryCostMapper}、
     * {@code ImpairmentMapper} 是同一份口径的三份副本，必须同改。
     */
    String SIGNED_AMOUNT = "CASE WHEN t.trans_type = 'COST_REALIZED' THEN 0 "
            + "WHEN t.quantity > 0 THEN COALESCE(t.cost_amount, 0) "
            + "WHEN t.quantity < 0 THEN -COALESCE(t.cost_amount, 0) "
            + "ELSE COALESCE(t.cost_amount, 0) END";

    /** 单号最大值（含已删行，坑 17） */
    @Select("SELECT MAX(doc_no) FROM inv_ledger_reconcile WHERE tenant_id = #{tenantId} AND doc_no LIKE #{prefix}")
    String selectMaxDocNoIncludeDeleted(@Param("tenantId") Long tenantId, @Param("prefix") String prefix);

    /**
     * 台账一侧：直接读 {@code inv_stock}（每 (物料,仓库,批次) 本来就唯一，不需要 GROUP BY）。
     * 租户条件由拦截器拼，不手写 tenant_id。
     */
    @Select("SELECT s.id AS stock_id, s.material_id, s.warehouse_id, s.batch_no, "
            + "s.quantity, s.qc_qty, s.blocked_qty, s.locked_qty, s.cost_price, s.updated_time "
            + "FROM inv_stock s WHERE s.deleted = FALSE")
    List<StockRow> selectStockRows();

    /**
     * 流水回放一侧：按 (物料,仓库,归一化批次) 聚合。
     *
     * <p>三个状态列与台账一一对应（D2）：{@code UNRESTRICTED}（含 {@code stock_status IS NULL}）↔ {@code quantity}、
     * {@code QC} ↔ {@code qc_qty}、{@code BLOCKED} ↔ {@code blocked_qty}。
     * 状态转移（{@code UN_TO_QC} 等）在流水里是一对 ±N，求和恒 0，所以逐状态比与总量比是同一套流水的两个视角。
     */
    @Select("SELECT t.material_id, t.warehouse_id, "
            + "COALESCE(NULLIF(TRIM(t.batch_no), ''), 'DEFAULT') AS batch_no, "
            + "COALESCE(SUM(CASE WHEN t.stock_status IS NULL OR t.stock_status = 'UNRESTRICTED' "
            + "THEN t.quantity ELSE 0 END), 0) AS un_qty, "
            + "COALESCE(SUM(CASE WHEN t.stock_status = 'QC' THEN t.quantity ELSE 0 END), 0) AS qc_qty, "
            + "COALESCE(SUM(CASE WHEN t.stock_status = 'BLOCKED' THEN t.quantity ELSE 0 END), 0) AS blocked_qty, "
            + "COALESCE(SUM(t.quantity), 0) AS total_qty, "
            + "COUNT(*) AS tx_count, "
            + "COALESCE(SUM(" + SIGNED_AMOUNT + "), 0) AS amount "
            + "FROM inv_transaction t WHERE t.deleted = FALSE "
            + "GROUP BY t.material_id, t.warehouse_id, COALESCE(NULLIF(TRIM(t.batch_no), ''), 'DEFAULT')")
    List<ReplayRow> selectReplayRows();

    /** 台账行（含 locked_qty：改小 quantity 时不能低于已预占量，D9 守卫②） */
    @Data
    class StockRow {
        private Long stockId;
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private BigDecimal quantity;
        private BigDecimal qcQty;
        private BigDecimal blockedQty;
        private BigDecimal lockedQty;
        private BigDecimal costPrice;
        private LocalDateTime updatedTime;
    }

    /** 回放聚合行（{@code txCount = 0} 在 SQL 里不会出现，缺行即代表零流水） */
    @Data
    class ReplayRow {
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private BigDecimal unQty;
        private BigDecimal qcQty;
        private BigDecimal blockedQty;
        private BigDecimal totalQty;
        private Integer txCount;
        private BigDecimal amount;
    }
}
