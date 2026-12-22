package com.yichen.sales.service;

import com.yichen.common.spi.ReturnAmountTrace;
import com.yichen.sales.entity.SalesReturn;
import com.yichen.sales.mapper.SalesReturnMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 销售退货单金额查询实现（M46 红字发票校验用）。
 * 只读、单表查询，供 finance 校验「红冲金额不得超过退货单金额」。
 */
@Service
@RequiredArgsConstructor
public class SalesReturnAmountTraceImpl implements ReturnAmountTrace {

    private final SalesReturnMapper salesReturnMapper;

    @Override
    public BigDecimal returnAmount(String bizType, Long bizId) {
        if (!"SAL_RET".equals(bizType) || bizId == null) {
            return null;
        }
        SalesReturn entity = salesReturnMapper.selectById(bizId);
        return entity == null ? null : entity.getTotalAmount();
    }
}
