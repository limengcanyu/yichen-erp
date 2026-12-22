package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.dto.BatchOutflow;
import com.yichen.inventory.entity.InvTransaction;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface InvTransactionMapper extends BaseMapper<InvTransaction> {

    /**
     * 某业务单据（出库方向）实际动到的批次汇总（M44）。
     *
     * <p>出库流水 {@code quantity} 是负数、{@code cost_amount} 是正数，这里 {@code -SUM(quantity)}
     * 统一成正数口径。按「先进先出顺序」返回（{@code MIN(id)}），因为摊分尾差要给最后一批。</p>
     */
    @Select("SELECT batch_no AS batchNo, -SUM(quantity) AS quantity, SUM(cost_amount) AS costAmount "
            + "FROM inv_transaction "
            + "WHERE deleted = FALSE AND biz_type = #{bizType} AND biz_id = #{bizId} "
            + "  AND material_id = #{materialId} AND quantity < 0 "
            + "GROUP BY batch_no ORDER BY MIN(id)")
    List<BatchOutflow> selectOutboundBatches(@Param("bizType") String bizType,
                                             @Param("bizId") Long bizId,
                                             @Param("materialId") Long materialId);
}
