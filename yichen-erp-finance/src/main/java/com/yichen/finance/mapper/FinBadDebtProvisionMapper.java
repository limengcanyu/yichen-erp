package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinBadDebtProvision;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 应收坏账准备计提单（M142）。除 BaseMapper 的增删改查外只需要一个「当日最大单号（含已删）」。
 */
@Mapper
public interface FinBadDebtProvisionMapper extends BaseMapper<FinBadDebtProvision> {

    /**
     * 当日最大单号，<b>包含已逻辑删除的行</b>（AGENTS 坑 17：按 BaseMapper 取 max 会因为 deleted 条件
     * 回退到被删的那张，撞 uk_fin_bad_debt_provision_doc）。自定义 @Select 不带 @TableLogic 条件，
     * tenant_id 由租户拦截器自动补。
     */
    @Select("SELECT doc_no FROM fin_bad_debt_provision WHERE doc_no LIKE #{prefix} || '%' "
            + "ORDER BY doc_no DESC LIMIT 1")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
