package com.yichen.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.base.dto.SerialAvailableView;
import com.yichen.base.dto.SerialStockFact;
import com.yichen.base.entity.BaseSerial;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 序列号档案 Mapper。
 *
 * <p>对 inv_stock 的两条查询是<b>裸 SQL 只读</b>：base 不依赖 inventory 的对象模型，
 * 只读「某物料某桶在不在、有多少」这一件事实（数量事实的唯一来源是 inv_stock）。
 */
public interface BaseSerialMapper extends BaseMapper<BaseSerial> {

    /**
     * 某物料在某仓的可用序列号（单据行选择器用）：只列桶里有非限制量的。
     *
     * <p>M68：额外信任 {@code base_serial.status='ACTIVE'}——冻结件不给选。这只是「别让人选到不该动的」，
     * 业务守卫仍在库存层的 {@code assertSerialOutbound}（选择器能被脚本绕过，守卫不能）。</p>
     */
    @Select("SELECT i.batch_no FROM inv_stock i "
            + "JOIN base_serial s ON s.material_id = i.material_id AND s.serial_no = i.batch_no "
            + "AND s.deleted = FALSE AND s.status = 'ACTIVE' "
            + "WHERE i.material_id = #{materialId} AND i.warehouse_id = #{warehouseId} "
            + "AND i.quantity - COALESCE(i.locked_qty, 0) > 0 AND i.deleted = FALSE "
            + "ORDER BY i.batch_no")
    List<String> selectInStockBatchNos(@Param("materialId") Long materialId, @Param("warehouseId") Long warehouseId);

    /** 批量取「在库数量 + 有量的仓库」——列表与详情共用，避免每行一次查询（坑 58：出口全部要回填） */
    @Select("<script>"
            + "SELECT i.material_id AS materialId, i.batch_no AS batchNo, "
            + "SUM(i.quantity) AS onHandQty, MAX(i.warehouse_id) AS warehouseId "
            + "FROM inv_stock i WHERE i.deleted = FALSE AND i.material_id IN "
            + "<foreach collection='materialIds' item='mid' open='(' separator=',' close=')'>#{mid}</foreach> "
            + "GROUP BY i.material_id, i.batch_no"
            + "</script>")
    List<SerialStockFact> selectStockFacts(@Param("materialIds") Collection<Long> materialIds);

    /**
     * 「可选号」清单（M67）：某物料在某仓、非限制量 > 0、且档案未冻结/未删除的序列号。
     *
     * <p>与 {@link #selectInStockBatchNos} 同一条事实（inv_stock 是数量唯一来源），
     * 多带成本与日期给选择器显示；额外信任 {@code base_serial.status='ACTIVE'}——人为冻结的件不给选。
     * 裸 SQL 拿不到 MyBatis-Plus 的租户拦截器，所以这里<b>显式带 tenant_id</b>（比既有 options 查询更严）。
     */
    @Select("<script>"
            + "SELECT s.serial_no AS serialNo, i.quantity AS quantity, i.cost_price AS costPrice, "
            + "s.production_date AS productionDate, s.warranty_end AS warrantyEnd, "
            + "s.inspection_status AS inspectionStatus "
            + "FROM base_serial s JOIN inv_stock i "
            + "  ON i.material_id = s.material_id AND i.batch_no = s.serial_no "
            + "WHERE s.deleted = FALSE AND i.deleted = FALSE "
            + "  AND s.tenant_id = #{tenantId} AND i.tenant_id = #{tenantId} "
            + "  AND s.material_id = #{materialId} AND s.status = 'ACTIVE' "
            + "  AND i.quantity - COALESCE(i.locked_qty, 0) > 0 "
            + "<if test='warehouseId != null'>AND i.warehouse_id = #{warehouseId} </if>"
            + "<if test='keyword != null and keyword != \"\"'>AND s.serial_no ILIKE CONCAT('%', #{keyword}, '%') </if>"
            + "ORDER BY s.serial_no LIMIT #{limit}"
            + "</script>")
    List<SerialAvailableView> selectAvailableForIssue(@Param("tenantId") Long tenantId,
                                                      @Param("materialId") Long materialId,
                                                      @Param("warehouseId") Long warehouseId,
                                                      @Param("keyword") String keyword,
                                                      @Param("limit") int limit);
}
