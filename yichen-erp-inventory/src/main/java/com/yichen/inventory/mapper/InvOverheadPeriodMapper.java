package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvOverheadPeriod;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InvOverheadPeriodMapper extends BaseMapper<InvOverheadPeriod> {

    /**
     * 当天单号最大值（<b>含已逻辑删除的行</b>）。
     * <p>坑 17：BaseMapper 的查询带 {@code deleted = false}，删掉当天最后一张后 max 会回退，
     * 而唯一索引不区分 deleted，下一张单直接撞键。所以走自定义 @Select。
     */
    @Select("SELECT MAX(doc_no) FROM inv_overhead_period WHERE tenant_id = #{tenantId} AND doc_no LIKE #{prefix}")
    String selectMaxDocNoIncludeDeleted(@Param("tenantId") Long tenantId, @Param("prefix") String prefix);
}
