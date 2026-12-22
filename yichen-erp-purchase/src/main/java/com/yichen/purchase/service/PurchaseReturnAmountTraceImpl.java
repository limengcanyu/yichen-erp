package com.yichen.purchase.service;

import com.yichen.common.spi.ReturnAmountTrace;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.mapper.PurchaseReturnMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 采购退货单金额查询实现（M46 红字发票校验用）。
 * 只读、单表查询，供 finance 校验「红冲金额不得超过退货单金额」。
 */
@Service
@RequiredArgsConstructor
public class PurchaseReturnAmountTraceImpl implements ReturnAmountTrace {

    private final PurchaseReturnMapper purchaseReturnMapper;

    @Override
    public BigDecimal returnAmount(String bizType, Long bizId) {
        if (!"PUR_RET".equals(bizType) || bizId == null) {
            return null;
        }
        PurchaseReturn entity = purchaseReturnMapper.selectById(bizId);
        return entity == null ? null : entity.getTotalAmount();
    }
}
