package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinAssetDepreciation;
import org.apache.ibatis.annotations.Mapper;

/**
 * 固定资产月度折旧明细 Mapper（M39）。
 * <p>不回写自定义 SQL：统计（按资产计月数）与期间列表都用 MP 内置方法 + QueryWrapper 完成，
 * 这样 deleted 条件由 @TableLogic 自动追加、tenant_id 由租户拦截器自动补，少一处手写就少一个坑。
 */
@Mapper
public interface FinAssetDepreciationMapper extends BaseMapper<FinAssetDepreciation> {
}
