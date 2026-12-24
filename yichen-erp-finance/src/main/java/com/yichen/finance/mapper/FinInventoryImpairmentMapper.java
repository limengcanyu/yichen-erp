package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinInventoryImpairment;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 存货跌价计提单头（M73）。
 */
public interface FinInventoryImpairmentMapper extends BaseMapper<FinInventoryImpairment> {

    /**
     * 当天计提单号最大值，<b>包含已逻辑删除的行</b>。
     * <p>BaseMapper 的查询带 {@code deleted = FALSE}，删掉当天最后一张后 max 会回退、新号与已删行重号，
     * 而 {@code uk_fin_impairment_doc} 也是 {@code WHERE deleted = FALSE} 唯一索引 → 不报错但审计上两个同号
     * （AGENTS.md 坑 17）。自定义 {@code @Select} 不会被 {@code @TableLogic} 追加条件，正是要这个效果。
     * <p>{@code tenant_id} 由租户拦截器自动补，这里手写会变成两个条件。
     */
    @Select("SELECT doc_no FROM fin_inventory_impairment WHERE doc_no LIKE #{prefix} || '%' "
            + "ORDER BY doc_no DESC LIMIT 1")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
