package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvStatusTransfer;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface InvStatusTransferMapper extends BaseMapper<InvStatusTransfer> {

    /**
     * 当天最大单号（含已逻辑删除）：删掉当天最后一张后，若只查未删行取 max，
     * 单号会回退并撞唯一索引 uk_inv_status_transfer_doc_no（逻辑删除不清唯一索引）。
     */
    @Select("SELECT MAX(doc_no) FROM inv_status_transfer WHERE tenant_id = #{tenantId} AND doc_no LIKE #{prefix}")
    String selectMaxDocNoIncludeDeleted(@Param("tenantId") Long tenantId, @Param("prefix") String prefix);
}
