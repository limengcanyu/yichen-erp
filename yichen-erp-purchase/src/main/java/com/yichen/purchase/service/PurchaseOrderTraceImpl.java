package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.PurchaseOrderTrace;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 入库单 ↔ 采购订单 关系查询实现（M12-K-A）。
 * 只读、两步批量查询，供 finance 的发票列表回填用。
 */
@Service
@RequiredArgsConstructor
public class PurchaseOrderTraceImpl implements PurchaseOrderTrace {

    private final PurchaseReceiveMapper receiveMapper;
    private final PurchaseOrderMapper orderMapper;

    @Override
    public Map<Long, String> orderNoByReceiveIds(Collection<Long> receiveIds) {
        if (receiveIds == null || receiveIds.isEmpty()) {
            return Map.of();
        }
        List<PurchaseReceive> receives = receiveMapper.selectList(new LambdaQueryWrapper<PurchaseReceive>()
                .in(PurchaseReceive::getId, receiveIds));
        Set<Long> orderIds = receives.stream()
                .map(PurchaseReceive::getOrderId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> noByOrder = orderMapper.selectBatchIds(orderIds).stream()
                .collect(Collectors.toMap(PurchaseOrder::getId, PurchaseOrder::getDocNo));
        Map<Long, String> result = new HashMap<>();
        for (PurchaseReceive receive : receives) {
            String no = receive.getOrderId() == null ? null : noByOrder.get(receive.getOrderId());
            if (no != null) {
                result.put(receive.getId(), no);
            }
        }
        return result;
    }

    @Override
    public Set<Long> receiveIdsByOrderNo(String orderNo) {
        if (!StringUtils.hasText(orderNo)) {
            return Set.of();
        }
        List<Long> orderIds = orderMapper.selectList(new LambdaQueryWrapper<PurchaseOrder>()
                        .like(PurchaseOrder::getDocNo, orderNo.trim()))
                .stream().map(PurchaseOrder::getId).toList();
        if (orderIds.isEmpty()) {
            return Set.of();
        }
        return receiveMapper.selectList(new LambdaQueryWrapper<PurchaseReceive>()
                        .in(PurchaseReceive::getOrderId, orderIds))
                .stream().map(PurchaseReceive::getId).collect(Collectors.toSet());
    }
}
