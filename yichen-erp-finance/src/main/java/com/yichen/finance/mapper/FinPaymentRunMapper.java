package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinPaymentRun;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface FinPaymentRunMapper extends BaseMapper<FinPaymentRun> {

    /**
     * 当天单号最大值，**把已逻辑删除的行也算进来**。
     * <p>坑 17：BaseMapper 查询带 {@code deleted = false}，删掉当天最后一张草稿后 max(doc_no) 会回退，
     * 而 {@code uk_fin_payment_run_doc_no} 不区分 deleted，insert 直接 DuplicateKeyException
     * （本测试类「删草稿后再建一张」就踩到了）。
     */
    @Select("SELECT MAX(doc_no) FROM fin_payment_run WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
