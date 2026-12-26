package com.yichen.report.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 工单成本报表取数（M59-A，见 docs/production-cost-accounting-design.md）。
 *
 * <p>三个必须记住的口径：
 * <ul>
 *   <li><b>完工入库与退料入库同形</b>：都是 {@code MES_IN + MES_WORK_ORDER}，只能靠
 *       {@code source_biz_no} 区分（退料非空）。抓漏这一条，退料会被算成完工、成本虚增。</li>
 *   <li><b>分项可空不等于 0</b>：V63 之前的历史流水没有分项，{@code SUM(COALESCE(...,0))} 会得 0，
 *       所以另返回 {@code componentCount}（有分项的行数），为 0 时页面显示「-」而不是 ¥0.00。</li>
 *   <li>租户条件由拦截器自动拼，<b>不要手写 tenant_id</b>；{@code deleted = FALSE} 必须手写。</li>
 * </ul>
 */
@Mapper
public interface WorkOrderCostMapper {

    /** 分页查询的一行：一张工单一个成品（按 biz_no + material_id 聚合） */
    @Data
    class WorkOrderRow {
        private String workOrderNo;
        private Long materialId;
        private String materialCode;
        private String materialName;
        private BigDecimal quantity;
        private BigDecimal bookedCost;
        private BigDecimal materialCost;
        private BigDecimal laborCost;
        private BigDecimal overheadCost;
        private Integer laborMinutes;
        /** 有分项值的入库行数：0 表示这张工单的成本没归集过（不是「成本为 0」） */
        private Integer componentCount;
        private LocalDateTime firstTime;
        private LocalDateTime lastTime;
    }

    /** 退料汇总（一张工单可能退多种料） */
    @Data
    class ReturnRow {
        private String workOrderNo;
        private BigDecimal quantity;
        private BigDecimal amount;
    }

    /** 重估差额汇总（{@code COST_ADJ} 与 {@code COST_REALIZED} 的 biz_no 都是工单号；M89 起两类都是重估差额） */
    @Data
    class AdjustRow {
        private String workOrderNo;
        private BigDecimal amount;
        private Integer adjustCount;
    }

    /** 单张入库流水（行展开用） */
    @Data
    class BatchRow {
        private Long transId;
        private String batchNo;
        private BigDecimal quantity;
        private BigDecimal costAmount;
        private LocalDateTime transTime;
    }

    /**
     * 完工入库按工单聚合。
     *
     * <p>{@code onlyAbnormal} 走 HAVING：料工费合计为 0 但有数量（MES 没归集成本）。
     * 过滤放在 SQL 里是为了分页正确——放到 Java 里过滤会让「本页 10 条」变成「本页 3 条」。
     */
    @Select("""
            <script>
            SELECT t.biz_no AS workOrderNo,
                   t.material_id AS materialId,
                   m.code AS materialCode,
                   m.name AS materialName,
                   SUM(t.quantity) AS quantity,
                   SUM(COALESCE(t.cost_amount, 0)) AS bookedCost,
                   SUM(COALESCE(t.material_cost_amount, 0)) AS materialCost,
                   SUM(COALESCE(t.labor_cost_amount, 0)) AS laborCost,
                   SUM(COALESCE(t.overhead_cost_amount, 0)) AS overheadCost,
                   MAX(t.labor_minutes) AS laborMinutes,
                   COUNT(t.material_cost_amount) + COUNT(t.labor_cost_amount)
                     + COUNT(t.overhead_cost_amount) AS componentCount,
                   MIN(t.trans_time) AS firstTime,
                   MAX(t.trans_time) AS lastTime
              FROM inv_transaction t
              LEFT JOIN base_material m ON m.id = t.material_id AND m.deleted = FALSE
             WHERE t.deleted = FALSE
               AND t.biz_type = 'MES_WORK_ORDER'
               AND t.trans_type = 'MES_IN'
               AND t.source_biz_no IS NULL
               <if test="from != null"> AND t.trans_time &gt;= #{from} </if>
               <if test="to != null"> AND t.trans_time &lt; #{to} </if>
               <if test="keyword != null and keyword != ''">
                 AND (t.biz_no ILIKE '%' || #{keyword} || '%'
                      OR m.code ILIKE '%' || #{keyword} || '%'
                      OR m.name ILIKE '%' || #{keyword} || '%')
               </if>
             GROUP BY t.biz_no, t.material_id, m.code, m.name
            <if test="onlyAbnormal">
            HAVING SUM(COALESCE(t.material_cost_amount, 0)
                       + COALESCE(t.labor_cost_amount, 0)
                       + COALESCE(t.overhead_cost_amount, 0)) = 0
               AND SUM(t.quantity) &gt; 0
            </if>
             ORDER BY MAX(t.trans_time) DESC, t.biz_no DESC
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<WorkOrderRow> selectRows(@Param("from") LocalDateTime from,
                                  @Param("to") LocalDateTime to,
                                  @Param("keyword") String keyword,
                                  @Param("onlyAbnormal") boolean onlyAbnormal,
                                  @Param("limit") int limit,
                                  @Param("offset") int offset);

    /** 与分页同口径的总数（条件必须与 selectRows 完全一致，否则页码会翻出空页） */
    @Select("""
            <script>
            SELECT COUNT(*) FROM (
                SELECT t.biz_no
                  FROM inv_transaction t
                  LEFT JOIN base_material m ON m.id = t.material_id AND m.deleted = FALSE
                 WHERE t.deleted = FALSE
                   AND t.biz_type = 'MES_WORK_ORDER'
                   AND t.trans_type = 'MES_IN'
                   AND t.source_biz_no IS NULL
                   <if test="from != null"> AND t.trans_time &gt;= #{from} </if>
                   <if test="to != null"> AND t.trans_time &lt; #{to} </if>
                   <if test="keyword != null and keyword != ''">
                     AND (t.biz_no ILIKE '%' || #{keyword} || '%'
                          OR m.code ILIKE '%' || #{keyword} || '%'
                          OR m.name ILIKE '%' || #{keyword} || '%')
                   </if>
                 GROUP BY t.biz_no, t.material_id
                <if test="onlyAbnormal">
                HAVING SUM(COALESCE(t.material_cost_amount, 0)
                           + COALESCE(t.labor_cost_amount, 0)
                           + COALESCE(t.overhead_cost_amount, 0)) = 0
                   AND SUM(t.quantity) &gt; 0
                </if>
            ) x
            </script>
            """)
    long countRows(@Param("from") LocalDateTime from,
                   @Param("to") LocalDateTime to,
                   @Param("keyword") String keyword,
                   @Param("onlyAbnormal") boolean onlyAbnormal);

    /** 退料汇总：source_biz_no 非空即退料，按工单归到那一行 */
    @Select("""
            <script>
            SELECT t.biz_no AS workOrderNo,
                   SUM(t.quantity) AS quantity,
                   SUM(COALESCE(t.cost_amount, 0)) AS amount
              FROM inv_transaction t
             WHERE t.deleted = FALSE
               AND t.biz_type = 'MES_WORK_ORDER'
               AND t.trans_type = 'MES_IN'
               AND t.source_biz_no IS NOT NULL
               <if test="from != null"> AND t.trans_time &gt;= #{from} </if>
               <if test="to != null"> AND t.trans_time &lt; #{to} </if>
             GROUP BY t.biz_no
            </script>
            """)
    List<ReturnRow> selectReturns(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** 重估差额汇总（含 MES 补报工时的重估与将来的费用分配重估） */
    @Select("""
            <script>
            SELECT t.biz_no AS workOrderNo,
                   SUM(COALESCE(t.cost_amount, 0)) AS amount,
                   COUNT(*) AS adjustCount
              FROM inv_transaction t
             WHERE t.deleted = FALSE
               AND t.biz_type = 'MES_WORK_ORDER'
               AND t.trans_type IN ('COST_ADJ', 'COST_REALIZED')
               <if test="from != null"> AND t.trans_time &gt;= #{from} </if>
               <if test="to != null"> AND t.trans_time &lt; #{to} </if>
             GROUP BY t.biz_no
            </script>
            """)
    List<AdjustRow> selectAdjusts(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** 某工单的分批入库明细（行展开） */
    @Select("""
            SELECT t.id AS transId, t.batch_no AS batchNo, t.quantity AS quantity,
                   COALESCE(t.cost_amount, 0) AS costAmount, t.trans_time AS transTime
              FROM inv_transaction t
             WHERE t.deleted = FALSE
               AND t.biz_type = 'MES_WORK_ORDER'
               AND t.trans_type = 'MES_IN'
               AND t.source_biz_no IS NULL
               AND t.biz_no = #{workOrderNo}
             ORDER BY t.trans_time, t.id
            """)
    List<BatchRow> selectBatches(@Param("workOrderNo") String workOrderNo);
}
