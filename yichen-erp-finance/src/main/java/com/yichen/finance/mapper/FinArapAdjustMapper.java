package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinArapAdjust;
import org.apache.ibatis.annotations.Mapper;

/**
 * 往来金额冲减流水（M83）。
 *
 * <p>写入方只有 {@code ArapService#reduceReceivable / #reducePayable} 两处；
 * 读取方只有 {@code ArapStatementService}。不要在别处插行——它是「amount 的历史」，
 * 多记一行会让对账单的期初倒推算错。
 */
@Mapper
public interface FinArapAdjustMapper extends BaseMapper<FinArapAdjust> {
}
