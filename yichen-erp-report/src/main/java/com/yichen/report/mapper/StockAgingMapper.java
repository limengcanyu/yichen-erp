package com.yichen.report.mapper;

import com.yichen.report.support.TransTypeScope;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 存货库龄取数（M72）。三条查询：结存键、参与回放的流水、最后动销日。
 *
 * <p><b>两个刻意的写法</b>：</p>
 * <ul>
 *   <li>{@code COALESCE(t.stock_status, 'UNRESTRICTED') = 'UNRESTRICTED'}：{@code stock_status} 是 MES 质检引入的列，
 *       历史流水可能是 NULL（真机当前 0 条，但老库会有）。把 NULL 当成「不是非限制」会让整段结存落到
 *       「无入库日期」档——数量不错、库龄全丢，用户看到的就是「一库房的货都不知道什么时候进的」。</li>
 *   <li>{@code COALESCE(t.trans_time, t.created_time)}：{@code trans_time} 可空（V6 补的列），
 *       {@code NULL < x} 求值为 NULL 会把该笔流水静默漏掉（M40 设计 §6-C10 同一个坑）。</li>
 * </ul>
 *
 * <p>租户条件由租户拦截器自动拼（本文件没有 {@code WITH}，不需要 {@link com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper}，
 * 见 AGENTS.md 坑 122 的适用边界）。{@code deleted = FALSE} 必须手写——{@code @Select} 不会自动带逻辑删除。</p>
 */
@Mapper
public interface StockAgingMapper {

    /** 结存键 + 物料 / 仓库名（关键字过滤在物料编码或名称上） */
    @Select("<script>"
            + "SELECT s.material_id, s.warehouse_id, s.batch_no, s.quantity, s.cost_price, "
            + "       s.qc_qty, s.blocked_qty, s.locked_qty, "
            + "       m.code AS material_code, m.name AS material_name, m.unit, "
            + "       w.name AS warehouse_name "
            + "FROM inv_stock s "
            + "JOIN base_material m ON m.id = s.material_id "
            + "LEFT JOIN base_warehouse w ON w.id = s.warehouse_id "
            + "WHERE s.deleted = FALSE "
            // 只统计非限制结存；纯质检行（quantity = 0 而 qc_qty > 0）不进明细
            + "  AND s.quantity &gt; 0 "
            + "<if test='warehouseId != null'> AND s.warehouse_id = #{warehouseId} </if>"
            + "<if test='keyword != null'> AND (m.code ILIKE #{keyword} OR m.name ILIKE #{keyword}) </if>"
            + "ORDER BY s.material_id, s.warehouse_id, s.batch_no"
            + "</script>")
    List<StockKeyRow> selectStockKeys(@Param("warehouseId") Long warehouseId,
                                      @Param("keyword") String keyword);

    /** 待回放流水条数（超上限就直接拒，不把数据拉回来再判断） */
    @Select("<script>"
            + "SELECT COUNT(*) FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "  AND COALESCE(t.stock_status, 'UNRESTRICTED') = 'UNRESTRICTED' "
            + "  AND t.quantity &lt;&gt; 0 "
            + "  AND COALESCE(t.trans_time, t.created_time) &lt;= #{asOfEnd} "
            + "<if test='materialIds != null and materialIds.size() &gt; 0'>"
            + "  AND t.material_id IN <foreach collection='materialIds' item='m' open='(' separator=',' close=')'>#{m}</foreach>"
            + "</if>"
            + "<if test='warehouseIds != null and warehouseIds.size() &gt; 0'>"
            + "  AND t.warehouse_id IN <foreach collection='warehouseIds' item='w' open='(' separator=',' close=')'>#{w}</foreach>"
            + "</if>"
            + "</script>")
    long countTransactions(@Param("materialIds") List<Long> materialIds,
                           @Param("warehouseIds") List<Long> warehouseIds,
                           @Param("asOfEnd") LocalDateTime asOfEnd);

    /**
     * 待回放流水，已按 {@code (物料, 仓库, 批次, 时间, id)} 升序——FIFO 的正确性完全依赖这个顺序，
     * 排序放在 SQL 里、Calculator 不再排（多排一次反而容易和 {@code id} 兜底顺序打架）。
     */
    @Select("<script>"
            + "SELECT t.material_id, t.warehouse_id, t.batch_no, "
            + "       COALESCE(t.trans_time, t.created_time) AS tx_time, t.quantity, t.biz_no "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "  AND COALESCE(t.stock_status, 'UNRESTRICTED') = 'UNRESTRICTED' "
            + "  AND t.quantity &lt;&gt; 0 "
            + "  AND COALESCE(t.trans_time, t.created_time) &lt;= #{asOfEnd} "
            + "<if test='materialIds != null and materialIds.size() &gt; 0'>"
            + "  AND t.material_id IN <foreach collection='materialIds' item='m' open='(' separator=',' close=')'>#{m}</foreach>"
            + "</if>"
            + "<if test='warehouseIds != null and warehouseIds.size() &gt; 0'>"
            + "  AND t.warehouse_id IN <foreach collection='warehouseIds' item='w' open='(' separator=',' close=')'>#{w}</foreach>"
            + "</if>"
            + "ORDER BY t.material_id, t.warehouse_id, t.batch_no, "
            + "         COALESCE(t.trans_time, t.created_time), t.id"
            + "</script>")
    List<TxAging> selectTransactions(@Param("materialIds") List<Long> materialIds,
                                     @Param("warehouseIds") List<Long> warehouseIds,
                                     @Param("asOfEnd") LocalDateTime asOfEnd);

    /**
     * 每个键最后一笔<b>消耗类</b>出库时间（判「最后动销日」）。
     *
     * <p>白名单来自 {@link TransTypeScope#CONSUME_SQL}——<b>调拨与状态转移不在内</b>：
     * 内部搬仓不是需求发生，算成动销会让呆滞料被洗白（设计 D15）。</p>
     */
    @Select("<script>"
            + "SELECT t.material_id, t.warehouse_id, t.batch_no, "
            + "       MAX(COALESCE(t.trans_time, t.created_time)) AS last_out_time "
            + "FROM inv_transaction t "
            + "WHERE t.deleted = FALSE "
            + "  AND COALESCE(t.stock_status, 'UNRESTRICTED') = 'UNRESTRICTED' "
            + "  AND t.quantity &lt; 0 "
            + "  AND t.trans_type IN (" + TransTypeScope.CONSUME_SQL + ") "
            + "  AND COALESCE(t.trans_time, t.created_time) &lt;= #{asOfEnd} "
            + "<if test='materialIds != null and materialIds.size() &gt; 0'>"
            + "  AND t.material_id IN <foreach collection='materialIds' item='m' open='(' separator=',' close=')'>#{m}</foreach>"
            + "</if>"
            + "<if test='warehouseIds != null and warehouseIds.size() &gt; 0'>"
            + "  AND t.warehouse_id IN <foreach collection='warehouseIds' item='w' open='(' separator=',' close=')'>#{w}</foreach>"
            + "</if>"
            + "GROUP BY t.material_id, t.warehouse_id, t.batch_no"
            + "</script>")
    List<LastOutRow> selectLastOut(@Param("materialIds") List<Long> materialIds,
                                   @Param("warehouseIds") List<Long> warehouseIds,
                                   @Param("asOfEnd") LocalDateTime asOfEnd);

    /** {@code inv_stock} 一行（结存键） */
    @Data
    class StockKeyRow {
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private BigDecimal quantity;
        private BigDecimal costPrice;
        private BigDecimal qcQty;
        private BigDecimal blockedQty;
        private BigDecimal lockedQty;
        private String materialCode;
        private String materialName;
        private String unit;
        private String warehouseName;
    }

    /** 参与回放的一条流水 */
    @Data
    class TxAging {
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private LocalDateTime txTime;
        private BigDecimal quantity;
        private String bizNo;
    }

    /** 最后动销日 */
    @Data
    class LastOutRow {
        private Long materialId;
        private Long warehouseId;
        private String batchNo;
        private LocalDateTime lastOutTime;
    }
}
