package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinAsset;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 固定资产卡片 Mapper（M39）。
 */
@Mapper
public interface FinAssetMapper extends BaseMapper<FinAsset> {

    /**
     * 当天资产编号的最大值，**包含已逻辑删除的行**。
     * <p>自定义 @Select 不会被 @TableLogic 追加 deleted 条件，所以这里必须显式写——正是要这个效果：
     * BaseMapper 的常规查询带 deleted = FALSE，删掉当天最后一张后 max 会回退，新编号与已删行重号，
     * uk_fin_asset_doc_no 也是 WHERE deleted = FALSE，不报错但审计上出现两个同名 FA 号（AGENTS.md 坑 17）。
     * <p>tenant_id 由租户拦截器自动补，手写一遍会变成两个条件。
     */
    @Select("SELECT doc_no FROM fin_asset WHERE doc_no LIKE #{prefix} || '%' "
            + "ORDER BY doc_no DESC LIMIT 1")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
