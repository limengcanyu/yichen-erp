package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinBankStatement;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface FinBankStatementMapper extends BaseMapper<FinBankStatement> {

    /**
     * 该期间单号最大值，<b>把已逻辑删除的行也算进来</b>。
     * <p>坑 17：{@code BaseMapper} 的查询带 {@code deleted = false}，删掉期间最后一张后 max 会回退，
     * 而 {@code uk_fin_bank_statement_doc_no} 不区分 deleted，insert 直接 DuplicateKeyException。</p>
     */
    @Select("SELECT MAX(doc_no) FROM fin_bank_statement WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
