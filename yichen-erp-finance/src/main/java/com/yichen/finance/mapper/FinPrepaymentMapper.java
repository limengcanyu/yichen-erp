package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.dto.PrepaymentBalanceRow;
import com.yichen.finance.entity.FinPrepayment;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface FinPrepaymentMapper extends BaseMapper<FinPrepayment> {

    /**
     * 当天单号最大值，**把已逻辑删除的行也算进来**。
     * <p>坑 17：BaseMapper 查询带 {@code deleted = false}，删掉当天最后一张后 max(doc_no) 会回退，
     * 而 {@code uk_fin_prepayment_doc_no} 不区分 deleted，insert 直接 DuplicateKeyException。
     */
    @Select("SELECT MAX(doc_no) FROM fin_prepayment WHERE doc_no LIKE CONCAT(#{prefix}, '%')")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);

    /**
     * 按供应商汇总预付余额（M64）：只统计未作废的单。
     * <p>用 {@code amount - applied_amount} 是**当前口径**（D4）——回答「供应商现在还压着多少钱」，
     * 不回答「上月底还剩多少」（那要走 fin_settlement 重放，坑 63）。
     * <p>这里的 {@code HAVING} 允许（与坑 41 相反）：余额已冲完的供应商不该出现在「还压着多少钱」列表里，
     * 且这个合计只在页面内自证、不与总账对账（坑 64 的判据）。
     */
    @Select("""
            SELECT supplier_id AS supplierId,
                   SUM(amount) AS totalAmount,
                   SUM(applied_amount) AS appliedAmount,
                   SUM(amount - applied_amount) AS unappliedAmount,
                   COUNT(*) AS count
            FROM fin_prepayment
            WHERE deleted = FALSE
              AND status <> 'VOID'
            GROUP BY supplier_id
            HAVING SUM(amount - applied_amount) <> 0
            ORDER BY SUM(amount - applied_amount) DESC
            """)
    List<PrepaymentBalanceRow> sumBySupplier();
}
