package com.yichen.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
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

    /** 某物料在某仓的可用序列号（单据行选择器用）：只列桶里有非限制量的 */
    @Select("SELECT i.batch_no FROM inv_stock i "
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
}
