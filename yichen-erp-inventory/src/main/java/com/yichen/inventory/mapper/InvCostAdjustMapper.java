package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvCostAdjust;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InvCostAdjustMapper extends BaseMapper<InvCostAdjust> {

    /**
     * 当天最大单号（含已逻辑删除）：逻辑删除不清唯一索引，只查未删行取 max 会让下一张单撞
     * uk_inv_cost_adjust_doc_no（与 ST/PR 同一坑）。
     */
    @Select("SELECT MAX(doc_no) FROM inv_cost_adjust WHERE tenant_id = #{tenantId} AND doc_no LIKE #{prefix}")
    String selectMaxDocNoIncludeDeleted(@Param("tenantId") Long tenantId, @Param("prefix") String prefix);
}
