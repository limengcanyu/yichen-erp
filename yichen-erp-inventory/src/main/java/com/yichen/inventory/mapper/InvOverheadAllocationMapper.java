package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvOverheadAllocation;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InvOverheadAllocationMapper extends BaseMapper<InvOverheadAllocation> {

    /** 当天单号最大值（含已删行，坑 17） */
    @Select("SELECT MAX(doc_no) FROM inv_overhead_allocation WHERE tenant_id = #{tenantId} AND doc_no LIKE #{prefix}")
    String selectMaxDocNoIncludeDeleted(@Param("tenantId") Long tenantId, @Param("prefix") String prefix);
}
