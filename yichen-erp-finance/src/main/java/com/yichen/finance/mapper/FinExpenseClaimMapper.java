package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinExpenseClaim;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface FinExpenseClaimMapper extends BaseMapper<FinExpenseClaim> {

    /**
     * 当天单号最大值，**把已逻辑删除的行也算进来**。
     * <p>坑 17：BaseMapper 的查询带 {@code deleted = false}，删掉当天最后一张后 max(doc_no) 会回退，
     * 而 {@code uk_fin_expense_claim_doc} 不区分 deleted，insert 直接 DuplicateKeyException。</p>
     */
    @Select("SELECT MAX(doc_no) FROM fin_expense_claim WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
