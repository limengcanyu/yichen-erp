package com.yichen.report.mapper;

import com.yichen.report.dto.SerialSearchRow;
import com.yichen.report.dto.SerialTraceComponent;
import com.yichen.report.dto.SerialTraceEvent;
import com.yichen.report.dto.SerialTraceView;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 序列号追溯取数（M65）：全部裸 SQL。
 *
 * <p>为什么不用各模块的 Mapper：追溯要一次 join 仓库/客户/供应商三张表，
 * 用实体 Mapper 会变成「查 N 次再在 Java 里拼」，而 report 依赖 base/inventory/purchase 但<b>不依赖 sales</b>
 * （依赖方向），所以客户表也只能写 SQL 而不能 import。裸 SQL 天然绕开这条限制。</p>
 *
 * <p>租户条件手写（{@code @Select} 不走租户拦截器的实体解析），与既有 MaxDocNo 一脉相承。</p>
 */
@Mapper
public interface SerialTraceMapper {

    /** 序列号档案（固有属性 + 建档来源） */
    @Select("SELECT id, material_id AS materialId, serial_no AS serialNo, batch_no AS batchNo, "
            + "production_date AS productionDate, warranty_end AS warrantyEnd, "
            + "inspection_status AS inspectionStatus, source_type AS sourceType, "
            + "source_doc_no AS sourceDocNo, status FROM base_serial "
            + "WHERE tenant_id = #{tenantId} AND serial_no = #{serialNo} AND deleted = FALSE "
            + "ORDER BY id DESC")
    List<SerialTraceView> selectSerials(@Param("tenantId") Long tenantId, @Param("serialNo") String serialNo);

    /** 物料编码/名称 */
    @Select("SELECT code, name FROM base_material WHERE id = #{materialId}")
    List<java.util.Map<String, Object>> selectMaterial(@Param("materialId") Long materialId);

    /** 该序列号的全部库存流水（时间线），带上仓库名与往来单位名 */
    @Select("SELECT t.id AS flowId, t.trans_time AS transTime, t.trans_type AS transType, "
            + "t.biz_type AS bizType, t.biz_no AS bizNo, t.biz_id AS bizId, t.material_id AS materialId, "
            + "t.warehouse_id AS warehouseId, "
            + "w.name AS warehouseName, t.quantity AS quantity, t.cost_amount AS costAmount, "
            + "COALESCE(sc.name, sp.name) AS partnerName, t.remark AS remark "
            + "FROM inv_transaction t "
            + "LEFT JOIN base_warehouse w ON w.id = t.warehouse_id "
            + "LEFT JOIN sales_delivery sd ON t.biz_type = 'SALES_DELIVERY' AND sd.id = t.biz_id "
            + "LEFT JOIN base_customer sc ON sc.id = sd.customer_id "
            + "LEFT JOIN purchase_receive pr ON t.biz_type = 'PURCHASE_RECEIVE' AND pr.id = t.biz_id "
            + "LEFT JOIN base_supplier sp ON sp.id = pr.supplier_id "
            + "WHERE t.tenant_id = #{tenantId} AND t.batch_no = #{serialNo} AND t.deleted = FALSE "
            + "ORDER BY t.id")
    List<SerialTraceEvent> selectEvents(@Param("tenantId") Long tenantId, @Param("serialNo") String serialNo);

    /** 当前在库位置（一件一桶，正常最多一条） */
    @Select("SELECT s.warehouse_id AS warehouseId, w.name AS warehouseName, s.quantity AS quantity "
            + "FROM inv_stock s LEFT JOIN base_warehouse w ON w.id = s.warehouse_id "
            + "WHERE s.tenant_id = #{tenantId} AND s.batch_no = #{serialNo} AND s.deleted = FALSE "
            + "AND s.quantity > 0 ORDER BY s.id")
    List<SerialTraceView.OnHand> selectOnHand(@Param("tenantId") Long tenantId, @Param("serialNo") String serialNo);

    /** 同工单（biz_id）的投料流水：追溯「这台机器吃了哪些料」 */
    @Select("SELECT t.material_id AS materialId, m.code AS materialCode, m.name AS materialName, "
            + "t.batch_no AS batchNo, t.quantity AS quantity "
            + "FROM inv_transaction t JOIN base_material m ON m.id = t.material_id "
            + "WHERE t.tenant_id = #{tenantId} AND t.biz_id = #{bizId} AND t.deleted = FALSE "
            + "AND t.trans_type IN ('PROD_ISSUE', 'MES_OUT', 'SUBCON_OUT') ORDER BY t.id")
    List<SerialTraceComponent> selectWorkOrderComponents(@Param("tenantId") Long tenantId,
                                                        @Param("bizId") Long bizId);

    /** 反查：某客户买到过哪些序列号（可按物料/序列号关键字过滤） */
    @Select("SELECT t.batch_no AS serialNo, t.material_id AS materialId, m.code AS materialCode, "
            + "m.name AS materialName, t.biz_no AS docNo, t.trans_time AS transTime, t.quantity AS quantity, "
            + "sd.customer_id AS customerId, c.name AS customerName "
            + "FROM inv_transaction t "
            + "JOIN sales_delivery sd ON sd.id = t.biz_id "
            + "JOIN base_customer c ON c.id = sd.customer_id "
            + "JOIN base_material m ON m.id = t.material_id "
            + "WHERE t.tenant_id = #{tenantId} AND t.trans_type = 'SALE_OUT' AND t.deleted = FALSE "
            // 只认序列号物料：批次物料的 batch_no 是批号（大量历史流水是 'DEFAULT'），
            // 混进「这个客户买过哪些序列号」就是噪音（M71 在「按客户」tab 上看到 DEFAULT 才发现）
            + "AND m.tracking = 'SERIAL' "
            + "AND sd.customer_id = #{customerId} "
            // keyword 必须显式给 jdbcType：不传时 `$ Is NULL` 让 PG 推不出参数类型，
            // 真机直接 500「could not determine data type of parameter」（M71 的「按客户」tab 一进就撞上）
            + "AND (#{keyword,jdbcType=VARCHAR} IS NULL OR #{keyword,jdbcType=VARCHAR} = '' "
            + "     OR t.batch_no ILIKE '%' || #{keyword,jdbcType=VARCHAR} || '%' "
            + "     OR m.code ILIKE '%' || #{keyword,jdbcType=VARCHAR} || '%' "
            + "     OR m.name ILIKE '%' || #{keyword,jdbcType=VARCHAR} || '%') "
            + "ORDER BY t.id DESC LIMIT #{limit}")
    List<SerialSearchRow> searchByCustomer(@Param("tenantId") Long tenantId,
                                          @Param("customerId") Long customerId,
                                          @Param("keyword") String keyword,
                                          @Param("limit") int limit);

    /** 序列号是否按单件管理（只认 SERIAL；LOT/NONE 物料也可能残留同名字符串，不参与追溯） */
    @Select("SELECT tracking FROM base_material WHERE tenant_id = #{tenantId} AND id = #{materialId}")
    String selectTracking(@Param("tenantId") Long tenantId, @Param("materialId") Long materialId);

    /** 期初/首笔入库时间（时间线展示用） */
    @Select("SELECT MIN(trans_time) FROM inv_transaction WHERE tenant_id = #{tenantId} "
            + "AND batch_no = #{serialNo} AND deleted = FALSE")
    java.time.LocalDateTime selectFirstInAt(@Param("tenantId") Long tenantId,
                                            @Param("serialNo") String serialNo);

    /** 单值取某个序列号在某仓的数量（供测试/调试，不在接口暴露） */
    @Select("SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE tenant_id = #{tenantId} "
            + "AND batch_no = #{serialNo} AND deleted = FALSE")
    BigDecimal selectTotalQty(@Param("tenantId") Long tenantId, @Param("serialNo") String serialNo);

    /** 今天（演示/测试用，避免在服务里直接依赖时钟） */
    @Select("SELECT CURRENT_DATE")
    LocalDate selectToday();

    // ==================== M71 反查（按单据 / 按物料+关键字） ====================

    /**
     * 公用 CTE：行源 `hit` + 在库 `stock` + 最后一条流水 `last_tx`。
     *
     * <p>三个口径点：
     * <ul>
     *   <li>`hit` 只认 `tracking = 'SERIAL'` 的物料——批次物料（LOT）在 `batch_no` 里放的是批号，
     *       混进来会造出「批次号被当成序列号」的假数据；</li>
     *   <li>`stock` / `last_tx` 都按 <b>(物料, 号) 两键</b>分，不按号单键：schema 的唯一键是
     *       `uk(tenant_id, material_id, serial_no)`，同号挂不同物料在库里是允许的；</li>
     *   <li>`last_tx` 用 `DISTINCT ON ... ORDER BY id DESC`，与 M65 时间线的升序同一基准（D11）。</li>
     * </ul>
     *
     * <p>维度条件用 `<choose>`：`docNo` 非空走「按单据」，否则走「按物料 / 关键字」。
     * 两种维度共用这一段，避免三份 SQL 各写一遍 hit 条件而漂掉。</p>
     */
    String BASE_CTE = "WITH hit AS ("
            + "SELECT DISTINCT t.material_id, t.batch_no AS serial_no FROM inv_transaction t "
            + "JOIN base_material m ON m.id = t.material_id "
            + "WHERE t.tenant_id = #{tenantId} AND t.deleted = FALSE "
            + "AND m.tracking = 'SERIAL' AND t.batch_no IS NOT NULL AND t.batch_no &lt;&gt; '' "
            + "<choose>"
            + "<when test='docNo != null'>AND t.biz_no = #{docNo} </when>"
            + "<otherwise>"
            + "<if test='materialId != null'>AND t.material_id = #{materialId} </if>"
            + "<if test='keyword != null'>AND (t.batch_no ILIKE '%' || #{keyword} || '%' "
            + "OR m.code ILIKE '%' || #{keyword} || '%' OR m.name ILIKE '%' || #{keyword} || '%') </if>"
            + "</otherwise>"
            + "</choose>"
            + "), stock AS ("
            + "SELECT s.material_id, s.batch_no AS serial_no, SUM(s.quantity) AS qty, "
            + "string_agg(DISTINCT w.name, '、') AS warehouse_name "
            + "FROM inv_stock s LEFT JOIN base_warehouse w ON w.id = s.warehouse_id "
            + "WHERE s.tenant_id = #{tenantId} AND s.deleted = FALSE AND s.quantity &gt; 0 "
            + "AND s.batch_no IN (SELECT serial_no FROM hit) "
            + "GROUP BY s.material_id, s.batch_no"
            + "), last_tx AS ("
            + "SELECT DISTINCT ON (t.material_id, t.batch_no) t.material_id, t.batch_no AS serial_no, "
            + "t.id, t.trans_type, t.trans_time, t.biz_no, w.name AS warehouse_name "
            + "FROM inv_transaction t LEFT JOIN base_warehouse w ON w.id = t.warehouse_id "
            + "WHERE t.tenant_id = #{tenantId} AND t.deleted = FALSE "
            + "AND t.batch_no IN (SELECT serial_no FROM hit) "
            + "ORDER BY t.material_id, t.batch_no, t.id DESC"
            + ")";

    /** 三个反查共用的一串 join（`hit` → 物料 / 在库 / 最后流水 / 序列号档案） */
    String BASE_JOIN = " JOIN base_material m ON m.id = h.material_id "
            + " LEFT JOIN stock st ON st.material_id = h.material_id AND st.serial_no = h.serial_no "
            + " LEFT JOIN last_tx lt ON lt.material_id = h.material_id AND lt.serial_no = h.serial_no "
            + " LEFT JOIN base_serial b ON b.tenant_id = #{tenantId} AND b.material_id = h.material_id "
            + "   AND b.serial_no = h.serial_no AND b.deleted = FALSE ";

    /** 两个筛选（检验结论 / 派生状态）；`status` 与 `inspectionStatus` 为空即不筛 */
    String FILTERS = "<if test='inspectionStatus != null'>"
            + "AND COALESCE(b.inspection_status, 'NONE') = #{inspectionStatus} </if>"
            + "<if test='status != null'>AND (" + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = #{status} </if>";

    /** 按物料 / 关键字反查（分页） */
    @Select("<script>" + BASE_CTE
            + "SELECT h.serial_no, h.material_id, m.code AS material_code, m.name AS material_name, "
            + "COALESCE(st.qty, 0) AS on_hand_qty, st.warehouse_name AS on_hand_warehouse, "
            + "lt.trans_type AS last_trans_type, lt.trans_time AS last_time, lt.biz_no AS last_doc_no, "
            + "lt.warehouse_name AS last_warehouse, "
            + "COALESCE(b.inspection_status, 'NONE') AS inspection_status, "
            + "(" + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL + ") AS status, "
            + "COUNT(*) OVER() AS total_count "
            + "FROM hit h" + BASE_JOIN
            + "WHERE 1 = 1 " + FILTERS
            + "ORDER BY lt.id DESC NULLS LAST "
            + "OFFSET #{offset} LIMIT #{limit}"
            + "</script>")
    List<com.yichen.report.dto.SerialRow> searchSerials(@Param("tenantId") Long tenantId,
                                                        @Param("docNo") String docNo,
                                                        @Param("materialId") Long materialId,
                                                        @Param("keyword") String keyword,
                                                        @Param("status") String status,
                                                        @Param("inspectionStatus") String inspectionStatus,
                                                        @Param("offset") int offset,
                                                        @Param("limit") int limit);

    /**
     * 按单据号反查（分页）：<b>每流水一行</b>——调拨单同一张单会成对出现转出/转入两行（D4）。
     * `doc*` 是本单动作，`last*` 是全局现状（D15），两者不能互相替代。
     */
    @Select("<script>" + BASE_CTE
            + "SELECT h.serial_no, h.material_id, m.code AS material_code, m.name AS material_name, "
            + "t.trans_type AS doc_trans_type, t.quantity AS doc_quantity, "
            + "COALESCE(sc.name, sp.name) AS doc_partner_name, "
            + "COALESCE(st.qty, 0) AS on_hand_qty, st.warehouse_name AS on_hand_warehouse, "
            + "lt.trans_type AS last_trans_type, lt.trans_time AS last_time, lt.biz_no AS last_doc_no, "
            + "lt.warehouse_name AS last_warehouse, "
            + "COALESCE(b.inspection_status, 'NONE') AS inspection_status, "
            + "(" + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL + ") AS status, "
            + "COUNT(*) OVER() AS total_count "
            + "FROM hit h"
            + " JOIN inv_transaction t ON t.tenant_id = #{tenantId} AND t.deleted = FALSE "
            + "   AND t.material_id = h.material_id AND t.batch_no = h.serial_no AND t.biz_no = #{docNo} "
            + " LEFT JOIN sales_delivery sd ON t.biz_type = 'SALES_DELIVERY' AND sd.id = t.biz_id "
            + " LEFT JOIN base_customer sc ON sc.id = sd.customer_id "
            + " LEFT JOIN purchase_receive pr ON t.biz_type = 'PURCHASE_RECEIVE' AND pr.id = t.biz_id "
            + " LEFT JOIN base_supplier sp ON sp.id = pr.supplier_id "
            + BASE_JOIN
            + "WHERE 1 = 1 " + FILTERS
            + "ORDER BY t.id DESC "
            + "OFFSET #{offset} LIMIT #{limit}"
            + "</script>")
    List<com.yichen.report.dto.SerialRow> searchByDoc(@Param("tenantId") Long tenantId,
                                                      @Param("docNo") String docNo,
                                                      @Param("materialId") Long materialId,
                                                      @Param("keyword") String keyword,
                                                      @Param("status") String status,
                                                      @Param("inspectionStatus") String inspectionStatus,
                                                      @Param("offset") int offset,
                                                      @Param("limit") int limit);

    /**
     * 分项计数（不受分页影响）：`hit` / join / 筛选与对应主查询完全一致，只把投影换成计数。
     *
     * <p>为什么不从分页行里数：分页只回 20 行，`summary` 要的是全集。
     * 为什么另起一条 SQL 而不在投影里堆 8 个 `SUM(...) OVER()`：窗口函数算的是「当前结果集」，
     * 加了 `LIMIT` 之后语义要靠人脑推，独立查询一眼就对。</p>
     */
    @Select("<script>" + BASE_CTE
            + "SELECT COUNT(*) AS total, "
            + "COALESCE(SUM(CASE WHEN ("
            + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = 'IN_STOCK' THEN 1 ELSE 0 END), 0) AS in_stock, "
            + "COALESCE(SUM(CASE WHEN ("
            + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = 'SOLD' THEN 1 ELSE 0 END), 0) AS sold, "
            + "COALESCE(SUM(CASE WHEN ("
            + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = 'CONSUMED' THEN 1 ELSE 0 END), 0) AS consumed, "
            + "COALESCE(SUM(CASE WHEN ("
            + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = 'DISPOSED' THEN 1 ELSE 0 END), 0) AS disposed, "
            + "COALESCE(SUM(CASE WHEN ("
            + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = 'SCRAPPED' THEN 1 ELSE 0 END), 0) AS \"out\", "
            + "COALESCE(SUM(CASE WHEN ("
            + com.yichen.report.support.SerialStatusDeriver.STATUS_CASE_SQL
            + ") = 'UNKNOWN' THEN 1 ELSE 0 END), 0) AS \"unknown\", "
            + "COALESCE(SUM(CASE WHEN COALESCE(b.inspection_status, 'NONE') = 'FAILED' "
            + "THEN 1 ELSE 0 END), 0) AS failed "
            + "FROM hit h"
            // 按单据时行源也是「每流水一行」（调拨成对），汇总必须跟着 join，
            // 否则 total 会变成「号数」而 rows 是「流水行数」，两者对不上（例 19 抓到）
            + "<if test='docNo != null'>"
            + " JOIN inv_transaction t ON t.tenant_id = #{tenantId} AND t.deleted = FALSE "
            + "   AND t.material_id = h.material_id AND t.batch_no = h.serial_no AND t.biz_no = #{docNo} "
            + "</if>"
            + BASE_JOIN
            + "WHERE 1 = 1 " + FILTERS
            + "</script>")
    com.yichen.report.dto.SerialSummary selectStatusSummary(@Param("tenantId") Long tenantId,
                                                            @Param("docNo") String docNo,
                                                            @Param("materialId") Long materialId,
                                                            @Param("keyword") String keyword,
                                                            @Param("status") String status,
                                                            @Param("inspectionStatus") String inspectionStatus);
}
