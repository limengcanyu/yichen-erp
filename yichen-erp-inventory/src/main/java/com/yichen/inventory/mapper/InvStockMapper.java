package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvStock;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

@Mapper
public interface InvStockMapper extends BaseMapper<InvStock> {

    /**
     * 库存状态转移：一条 UPDATE 同时完成「源状态列扣减 + 目标状态列增加」，
     * 源状态数量不足时更新 0 行（并发下两张单抢同一批质检库存，后到的必然失败）。
     *
     * <p>fromCol / toCol 只由 {@code InventoryService.columnOf()} 的白名单映射给出，
     * 不接受外部输入，因此可以用 ${} 拼列名。
     */
    @Update("UPDATE inv_stock SET ${fromCol} = ${fromCol} - #{qty}, ${toCol} = ${toCol} + #{qty}, "
            + "version = version + 1, updated_time = CURRENT_TIMESTAMP "
            + "WHERE deleted = FALSE AND material_id = #{materialId} AND warehouse_id = #{warehouseId} "
            + "AND batch_no = #{batchNo} AND ${fromCol} >= #{qty}")
    int moveStatusQty(@Param("materialId") Long materialId,
                      @Param("warehouseId") Long warehouseId,
                      @Param("batchNo") String batchNo,
                      @Param("fromCol") String fromCol,
                      @Param("toCol") String toCol,
                      @Param("qty") BigDecimal qty);
}
