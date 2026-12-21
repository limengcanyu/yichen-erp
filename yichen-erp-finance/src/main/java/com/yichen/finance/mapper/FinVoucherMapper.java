package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinVoucher;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface FinVoucherMapper extends BaseMapper<FinVoucher> {

    /**
     * 当日最大凭证号，<b>包含已逻辑删除的行</b>。
     * <p>反结转会把结转凭证逻辑删除，若按 BaseMapper 的常规查询取 max，号会回退到被删的那张，
     * 新凭证号与已删凭证重号（uk_fin_voucher_doc_no 是 WHERE deleted = FALSE 的部分索引，不会报错，
     * 但审计上会出现「同一个 PZ 号出现两次」）。见 AGENTS.md「逻辑删除会让当天单号最大值回退」。
     * <p>自定义 @Select 不会被 @TableLogic 追加 deleted 条件；tenant_id 由租户拦截器自动补。
     */
    @Select("SELECT doc_no FROM fin_voucher WHERE doc_no LIKE #{prefix} || '%' "
            + "ORDER BY doc_no DESC LIMIT 1")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
