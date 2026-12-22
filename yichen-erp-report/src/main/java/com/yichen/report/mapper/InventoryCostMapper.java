package com.yichen.report.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 存货成本报表取数（M40）。
 *
 * <p>三个注意点：
 * <ul>
 *   <li>{@code @Select} 自定义 SQL 不会自动加逻辑删除条件——{@code deleted = FALSE} 必须手写；
 *       租户条件由 {@code TenantLineInnerInterceptor} 自动拼，**不要手写 tenant_id**（写了两遍条件，值不同时静默查空）。</li>
 *   <li>时间一律 {@code COALESCE(t.trans_time, t.created_time)}：{@code trans_time} 是 V6 补的列，可空，
 *       {@code NULL < x} 求值为 NULL 会把该笔流水静默漏掉（设计文档 §6-C10）。</li>
 *   <li>金额方向靠 {@code quantity} 符号：正入负出、{@code quantity = 0} 时按 {@code cost_amount} 原样加
 *       （成本重估的差额行）。不按 {@code trans_type} 白名单判断（§6-C1）。</li>
 * </ul>
 */
@Mapper
public interface InventoryCostMapper {

    /**
     * 带符号金额表达式：入 +、出 −、调金额按原符号。
     * 注意 {@code >} / {@code <} 必须写成 XML 实体——本常量会被拼进 {@code <script>} 里当作 XML 解析。
     */
    String SIGNED_AMOUNT = "CASE WHEN t.quantity &gt; 0 THEN COALESCE(t.cost_amount, 0) "
            + "WHEN t.quantity &lt; 0 THEN -COALESCE(t.cost_amount, 0) "
            + "ELSE COALESCE(t.cost_amount, 0) END";

    /**
     * 当前会进总账（1405）的库存流水类型。
     *
     * <p>系统契约：采购入库、销售出库、成本重估、生产领料/完工（M41）、盘点盈亏与手工修正（M42）
     * 七类业务自动记账（M43 起含采购退货 PUR_RET，M44 起含销售退货 SALE_RET）；<b>调拨与状态转移不记账</b>——它们成对产生 ±金额、合计恒为 0，
     * 记了只是多出一堆反向凭证（设计文档 M42 §3.2）。
     *
     * <p>历史教训（AGENTS.md 坑 40）：给某类业务补记账时，如果白名单没同步加类型，
     * 补出来的凭证不会被算进 {@code bookedAmount}，报表反而更不平。
     * 同理，M41/M42 上线前的历史流水没有凭证，纳入白名单会让它们看起来「已记账」而 1405 没多，
     * 必须先跑对应补账接口：{@code POST /finance/production/backfill}（M41）、
     * {@code POST /finance/stock-adjust/backfill}（M42）。
     */
    String BOOKED_TRANS_TYPES = "'PUR_IN','PUR_RET','SALE_OUT','SALE_RET','COST_ADJ','MES_IN','MES_OUT',"
            + "'CHECK_IN','CHECK_OUT','OTHER_IN','OTHER_OUT'";

    /**
     * 库存期初的流水类型（与 {@code StockOpeningService.TRANS_TYPE} 同值）。
     *
     * <p><b>它不在 {@link #BOOKED_TRANS_TYPES} 里，而且不能加进去</b>：期初库存单不出凭证，
     * 总账那侧的存货期初由期初凭证承担，{@code openingGlBalance} 已经把它扣掉；
     * 若再把期初流水算成「已记账」，同一笔钱会被计两次（AGENTS.md 坑 40/47）。
     */
    String OPENING_TRANS_TYPE = "'OPENING_IN'";

    /**
     * 期初累计：[最早的流水, beforeTime) 区间的数量与带符号金额。
     * 不从台账倒推——移动加权每步都做过 4 位舍入，历史单价不可复现。
     */
    @Select("<script>"
            + "SELECT COALESCE(SUM(t.quantity), 0) AS qty, "
            + "COALESCE(SUM(" + SIGNED_AMOUNT + "), 0) AS amount, "
            + "COALESCE(SUM(CASE WHEN t.trans_type IN (" + BOOKED_TRANS_TYPES + ") "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS booked_amount "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE AND t.material_id = #{materialId} "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{beforeTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "<if test='batchNo != null'>AND t.batch_no = #{batchNo} </if>"
            + "</script>")
    OpeningRow selectOpening(@Param("materialId") Long materialId,
                             @Param("warehouseId") Long warehouseId,
                             @Param("batchNo") String batchNo,
                             @Param("beforeTime") LocalDateTime beforeTime);

    /**
     * 区间内流水（半开区间 [fromTime, toTime)），按业务时间 + id 升序。
     * 多取一行用于判断是否超过上限，调用方据此提示缩小日期范围。
     */
    @Select("<script>"
            + "SELECT t.id AS id, "
            + "COALESCE(t.trans_time, t.created_time) AS trans_time, "
            + "t.doc_no AS doc_no, t.trans_type AS trans_type, t.biz_type AS biz_type, "
            + "t.biz_no AS biz_no, t.quantity AS quantity, COALESCE(t.cost_amount, 0) AS cost_amount, "
            + "t.stock_status AS stock_status, t.quality_status AS quality_status, t.remark AS remark "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE AND t.material_id = #{materialId} "
            + "AND COALESCE(t.trans_time, t.created_time) &gt;= #{fromTime} "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "<if test='batchNo != null'>AND t.batch_no = #{batchNo} </if>"
            + "ORDER BY COALESCE(t.trans_time, t.created_time), t.id "
            + "LIMIT #{limit}"
            + "</script>")
    List<TxRow> selectLines(@Param("materialId") Long materialId,
                            @Param("warehouseId") Long warehouseId,
                            @Param("batchNo") String batchNo,
                            @Param("fromTime") LocalDateTime fromTime,
                            @Param("toTime") LocalDateTime toTime,
                            @Param("limit") int limit);

    /**
     * 截至 toTime 的结存聚合（物料 × 仓库 × 批次）。
     * 不加 {@code HAVING}：已发完的批次（{@code total_qty=0}）也要返回，由调用方挡在表格外但计入汇总。
     * 否则「已发完批次里只有出库凭证、没有入库」这类历史差异会让 totalAmount 与 bookedAmount 口径错位。
     */
    @Select("<script>"
            + "SELECT t.material_id AS material_id, t.warehouse_id AS warehouse_id, t.batch_no AS batch_no, "
            + "COALESCE(SUM(CASE WHEN t.stock_status IS NULL OR t.stock_status = 'UNRESTRICTED' "
            + "THEN t.quantity ELSE 0 END), 0) AS qty, "
            + "COALESCE(SUM(CASE WHEN t.stock_status = 'QC' THEN t.quantity ELSE 0 END), 0) AS qc_qty, "
            + "COALESCE(SUM(CASE WHEN t.stock_status = 'BLOCKED' THEN t.quantity ELSE 0 END), 0) AS blocked_qty, "
            + "COALESCE(SUM(t.quantity), 0) AS total_qty, "
            + "COALESCE(SUM(COALESCE(t.cost_amount, 0)), 0) AS amount_raw, "
            + "COALESCE(SUM(" + SIGNED_AMOUNT + "), 0) AS amount, "
            + "COALESCE(SUM(CASE WHEN t.trans_type IN (" + BOOKED_TRANS_TYPES + ") "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS booked_amount, "
            // M54：期初库存单独成列。它既不是「本期入库」（不进白名单）、也不该算「未记账」——
            // 期初凭证已经承担了总账那一侧，混进 unbooked 会让报表长期显示「期初那笔没记账」
            + "COALESCE(SUM(CASE WHEN t.trans_type = " + OPENING_TRANS_TYPE + " "
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS opening_amount "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "AND COALESCE(t.trans_time, t.created_time) &lt; #{toTime} "
            + "<if test='warehouseId != null'>AND t.warehouse_id = #{warehouseId} </if>"
            + "<if test='materialId != null'>AND t.material_id = #{materialId} </if>"
            + "GROUP BY t.material_id, t.warehouse_id, t.batch_no "
            + "ORDER BY SUM(" + SIGNED_AMOUNT + ") DESC, t.material_id"
            + "</script>")
    List<ValuationAggRow> selectValuation(@Param("toTime") LocalDateTime toTime,
                                          @Param("warehouseId") Long warehouseId,
                                          @Param("materialId") Long materialId);

    @Data
    class OpeningRow {
        private BigDecimal qty;
        private BigDecimal amount;
    }

    @Data
    class TxRow {
        private Long id;
        private LocalDateTime transTime;
        private String docNo;
        private String transType;
        private String bizType;
        private String bizNo;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private String stockStatus;
        private String qualityStatus;
        private String remark;
    }

    @Data
    class ValuationAggRow {
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private BigDecimal qty;
        private BigDecimal qcQty;
        private BigDecimal blockedQty;
        private BigDecimal totalQty;
        /** 无方向的金额累加（仅供参考，比方向累加更容易看出「出库金额被重复计」这类错误） */
        private BigDecimal amountRaw;
        /** 带符号金额累加 = 结存金额 */
        private BigDecimal amount;
        /** 其中已经进总账的部分（采购入库 / 销售出库 / 成本重估） */
        private BigDecimal bookedAmount;
        /** 其中属于库存期初的部分（M54；既不进 booked，也不算未记账） */
        private BigDecimal openingAmount;
    }
}
