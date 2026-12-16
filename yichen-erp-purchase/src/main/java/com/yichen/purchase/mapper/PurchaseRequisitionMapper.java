package com.yichen.purchase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.purchase.entity.PurchaseRequisition;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PurchaseRequisitionMapper extends BaseMapper<PurchaseRequisition> {

    /**
     * 当天最大单号（含已逻辑删除的单据）。
     *
     * <p>BaseMapper 的查询会被逻辑删除过滤，删掉一张单后 count/max 会退回旧值，
     * 而唯一索引 (tenant_id, doc_no) 是含已删行的，于是下一张单直接撞号。
     */
    @Select("SELECT MAX(doc_no) FROM pur_requisition WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
