package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.mapper.FinPayableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 应付开票金额只读查询（M12-K-A）。
 * 供 purchase 模块算采购订单的「已入库金额 / 已开票金额」，不反向依赖 purchase。
 */
@Service
@RequiredArgsConstructor
public class InvoiceQueryService {

    private final FinPayableMapper payableMapper;

    /** 入库单 id → 该应付金额合计（= 入库金额） */
    public Map<Long, BigDecimal> payableAmountByReceiveIds(Collection<Long> receiveIds) {
        return sumByReceiveIds(receiveIds, false);
    }

    /** 入库单 id → 该应付已开票金额合计 */
    public Map<Long, BigDecimal> invoicedAmountByReceiveIds(Collection<Long> receiveIds) {
        return sumByReceiveIds(receiveIds, true);
    }

    private Map<Long, BigDecimal> sumByReceiveIds(Collection<Long> receiveIds, boolean invoiced) {
        if (receiveIds == null || receiveIds.isEmpty()) {
            return Map.of();
        }
        List<FinPayable> payables = payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                .in(FinPayable::getBizId, receiveIds));
        Map<Long, BigDecimal> sum = new HashMap<>();
        for (FinPayable payable : payables) {
            BigDecimal value = invoiced ? payable.getInvoicedAmount() : payable.getAmount();
            if (value == null) {
                continue;
            }
            sum.merge(payable.getBizId(), value, BigDecimal::add);
        }
        return sum;
    }
}
