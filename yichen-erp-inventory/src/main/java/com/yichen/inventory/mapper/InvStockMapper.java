package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvStock;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;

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

    /**
     * 台账核对纠正（M88）：把两列设为给定值。
     *
     * <p>「不改的那一列」由调用方传**当前值**（服务已读出来），所以这条 UPDATE 总是写两列，
     * 不会用 {@code updateById} 的「跳 null」语义去猜意图（坑 16）。
     *
     * <p>乐观校验用 {@code updated_time} 精确相等（值来自同一次 {@code selectStockRows}，
     * 时间精度是 PG 的微秒，往返一致）：核对单是「读出来 → 人看清单 → 再点执行」，
     * 期间业务可能改过同一行（设计 D13）。0 行即代表冲突，调用方要显性报错（坑 52：本项目
     * {@code updateById} 更新 0 行不抛异常）。
     */
    @Update("UPDATE inv_stock SET quantity = #{quantity}, cost_price = #{costPrice}, "
            + "version = version + 1, updated_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND deleted = FALSE AND updated_time = #{expectedTime}")
    int correctStock(@Param("id") Long id,
                     @Param("quantity") BigDecimal quantity,
                     @Param("costPrice") BigDecimal costPrice,
                     @Param("expectedTime") LocalDateTime expectedTime);

    /**
     * 台账核对反做（M88）：把纠正后的值写回纠正前的值。
     *
     * <p>这里用**值校验**而不是时间戳：反做时手上没有「纠正后的 updated_time」，
     * 但有「纠正后的 quantity / cost_price」（核对行里的 new_qty / new_price）。
     * 值对不上说明纠正之后又被业务改过，必须拒绝（设计 D14）。
     */
    @Update("UPDATE inv_stock SET quantity = #{quantity}, cost_price = #{costPrice}, "
            + "version = version + 1, updated_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND deleted = FALSE AND quantity = #{fromQty} AND cost_price = #{fromPrice}")
    int restoreStock(@Param("id") Long id,
                     @Param("quantity") BigDecimal quantity,
                     @Param("costPrice") BigDecimal costPrice,
                     @Param("fromQty") BigDecimal fromQty,
                     @Param("fromPrice") BigDecimal fromPrice);
}
