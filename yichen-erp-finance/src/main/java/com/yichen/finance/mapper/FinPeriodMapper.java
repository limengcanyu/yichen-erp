package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.dto.PeriodStat;
import com.yichen.finance.entity.FinPeriod;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface FinPeriodMapper extends BaseMapper<FinPeriod> {

    /**
     * 按期间统计已记账凭证数与借贷合计。
     * 不手写 tenant_id：租户拦截器会给这条 @Select 自动补条件（与项目其它自定义 SQL 一致）。
     */
    @Select("SELECT to_char(voucher_date, 'YYYY-MM') AS period, COUNT(*) AS voucher_count, "
            + "COALESCE(SUM(total_debit), 0) AS debit_total, COALESCE(SUM(total_credit), 0) AS credit_total "
            + "FROM fin_voucher WHERE status = 'POSTED' AND deleted = FALSE GROUP BY 1")
    List<PeriodStat> statByPeriod();

    /** 该期间内借贷不平衡的已记账凭证单号（关账前置校验，正常应为空） */
    @Select("SELECT doc_no FROM fin_voucher WHERE status = 'POSTED' AND deleted = FALSE "
            + "AND to_char(voucher_date, 'YYYY-MM') = #{period} AND total_debit <> total_credit")
    List<String> selectUnbalancedDocNos(@org.apache.ibatis.annotations.Param("period") String period);
}
