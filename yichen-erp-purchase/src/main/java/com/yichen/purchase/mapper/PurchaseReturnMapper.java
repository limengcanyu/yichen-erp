package com.yichen.purchase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.purchase.entity.PurchaseReturn;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PurchaseReturnMapper extends BaseMapper<PurchaseReturn> {

    /**
     * 当天最大单号（含已逻辑删除的单据）。
     *
     * <p>BaseMapper 的查询被逻辑删除过滤，删掉当天最后一张 PT 后 max 会退回旧值，
     * 而 uk_purchase_return_doc_no 不区分 deleted，下一张单直接撞唯一索引（坑 17）。</p>
     */
    @Select("SELECT MAX(doc_no) FROM purchase_return WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
