package com.yichen.purchase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.purchase.entity.PurSubcontractReceipt;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PurSubcontractReceiptMapper extends BaseMapper<PurSubcontractReceipt> {

    /**
     * 取该前缀下最大的单号（<b>含逻辑删除的行</b>）。
     *
     * <p>坑 17：唯一索引 (tenant_id, doc_no) 不区分 deleted，删掉当天最后一张后
     * 若按 BaseMapper（自带 deleted = FALSE）取 max，会拿到更早的单号并撞唯一索引。</p>
     */
    @Select("SELECT MAX(doc_no) FROM pur_subcontract_receipt WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
