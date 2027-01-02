package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinSurchargeRate;
import org.apache.ibatis.annotations.Mapper;

/**
 * 附加税费率配置（M149，单行/租户）。BaseMapper 够用。
 */
@Mapper
public interface FinSurchargeRateMapper extends BaseMapper<FinSurchargeRate> {
}
