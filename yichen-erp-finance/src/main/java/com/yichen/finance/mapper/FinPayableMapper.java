package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinPayable;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface FinPayableMapper extends BaseMapper<FinPayable> {

    /**
     * 价税分离不一致的应付行（M144 关账检查 TAX_SPLIT_INCONSISTENT，WARN）。
     * <p>只查 net/tax 都非空的行：V108 之前的历史行是 NULL，属「未拆分」而非「拆错」。
     */
    @Select("""
            SELECT id, doc_no, biz_no, amount, net_amount, tax_amount
            FROM fin_payable
            WHERE deleted = FALSE AND net_amount IS NOT NULL AND tax_amount IS NOT NULL
              AND ABS(net_amount + tax_amount - amount) > 0.01
            ORDER BY id
            """)
    List<Map<String, Object>> selectTaxSplitInconsistent();
}
