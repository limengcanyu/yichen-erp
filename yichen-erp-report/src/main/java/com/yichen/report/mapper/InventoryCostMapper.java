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
     * <p>系统契约：只有采购入库、销售出库、成本重估三处自动记账。
     * <b>MES 完工入库 / 领料出库、盘点盈亏、手工库存修正都不动 1405</b>——
     * 所以流水总额天然大于存货科目余额，对账必须把这一部分单独拆出来，
     * 否则报表永远显示「不平 N 千」，财务看不出哪一笔是真问题。
     * M41 把生产领料（MES_OUT）/ 完工入库（MES_IN）也纳入了记账范围，白名单同步扩充。
     * 注意：M41 上线前的历史 MES 流水没有凭证，纳入白名单会让它们看起来「已记账」而 1405 没多，
     * 必须跑一次 {@code POST /finance/production/backfill} 把历史补齐（设计文档 §5.6）。
     * 将来再给盘点/修正补记账时，**这里还要同步改**。
     */
    String BOOKED_TRANS_TYPES = "'PUR_IN','SALE_OUT','COST_ADJ','MES_IN','MES_OUT'";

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
            + "THEN " + SIGNED_AMOUNT + " ELSE 0 END), 0) AS booked_amount "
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
    }
}
