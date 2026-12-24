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
            + "AND sd.customer_id = #{customerId} "
            + "AND (#{keyword} IS NULL OR #{keyword} = '' OR t.batch_no ILIKE '%' || #{keyword} || '%' "
            + "     OR m.code ILIKE '%' || #{keyword} || '%' OR m.name ILIKE '%' || #{keyword} || '%') "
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
}
