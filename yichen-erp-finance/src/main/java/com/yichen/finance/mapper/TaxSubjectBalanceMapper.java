package com.yichen.finance.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;

/**
 * 税费科目余额只读查询（M149）。
 *
 * <p>缴纳与反结转都要回答「这个科目现在挂了多少」——金额来自科目余额而不是单据金额，
 * 所以必须直接读 {@code fin_voucher_line}，不能拿计提单/结转单的字段凑。
 *
 * <p>与 M147 的 {@code VatFilingMapper} 保持同一口径：只算 {@code status='POSTED'} 且未删除的凭证，
 * 且<b>不按 bizType 过滤</b>（余额是所有来源的净额，结转/缴纳本身也要算进去）。
 */
@Mapper
public interface TaxSubjectBalanceMapper {

    /**
     * 某科目截至此刻的<b>贷方净额</b>（贷 − 借）。负债类科目正数 = 还挂着多少未交/未付。
     *
     * @param code 科目编码（如 {@code 2221-06}）
     */
    @Select("SELECT COALESCE(SUM(l.credit_amount - l.debit_amount), 0) "
            + "FROM fin_voucher_line l JOIN fin_voucher v ON v.id = l.voucher_id "
            + "WHERE v.deleted = FALSE AND v.status = 'POSTED' AND l.subject_code = #{code}")
    BigDecimal selectCreditNet(@Param("code") String code);
}
