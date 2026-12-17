package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.PurchaseReceiveTrace;
import com.yichen.common.spi.ReceiveLine;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 采购入库行读取与「已开票数量」累加实现（M12-K-B）。
 * finance 侧按需注入，实现放在 purchase，避免 finance 反向依赖 purchase。
 */
@Service
@RequiredArgsConstructor
public class PurchaseReceiveTraceImpl implements PurchaseReceiveTrace {

    private final PurchaseReceiveItemMapper receiveItemMapper;

    @Override
    public List<ReceiveLine> receiveLines(Long receiveId) {
        if (receiveId == null) {
            return List.of();
        }
        List<PurchaseReceiveItem> items = receiveItemMapper.selectList(
                new LambdaQueryWrapper<PurchaseReceiveItem>()
                        .eq(PurchaseReceiveItem::getReceiveId, receiveId)
                        .orderByAsc(PurchaseReceiveItem::getId));
        List<ReceiveLine> lines = new ArrayList<>(items.size());
        for (PurchaseReceiveItem item : items) {
            lines.add(new ReceiveLine(item.getId(), item.getOrderItemId(), item.getMaterialId(),
                    item.getQuantity(), item.getPrice(), zeroIfNull(item.getInvoicedQty())));
        }
        return lines;
    }

    @Override
    public Map<Long, BigDecimal> orderItemInvoicedQty(Collection<Long> orderItemIds) {
        if (orderItemIds == null || orderItemIds.isEmpty()) {
            return Map.of();
        }
        List<PurchaseReceiveItem> sums = receiveItemMapper.sumInvoicedQtyByOrderItem(orderItemIds);
        Map<Long, BigDecimal> result = new HashMap<>();
        for (PurchaseReceiveItem row : sums) {
            if (row.getOrderItemId() != null && row.getInvoicedQty() != null) {
                result.put(row.getOrderItemId(), row.getInvoicedQty());
            }
        }
        return result;
    }

    @Override
    public int incrementInvoicedQty(Map<Long, BigDecimal> deltaByReceiveItemId) {
        if (deltaByReceiveItemId == null || deltaByReceiveItemId.isEmpty()) {
            return 0;
        }
        // 同一入库行出现多次时先合并，避免两次条件更新互相看不到对方
        Map<Long, BigDecimal> merged = new LinkedHashMap<>();
        deltaByReceiveItemId.forEach((id, delta) -> {
            if (id != null && delta != null && delta.signum() != 0) {
                merged.merge(id, delta, BigDecimal::add);
            }
        });
        int updated = 0;
        for (Map.Entry<Long, BigDecimal> entry : merged.entrySet()) {
            if (Objects.equals(entry.getValue(), BigDecimal.ZERO)) {
                continue;
            }
            updated += receiveItemMapper.addInvoicedQty(entry.getKey(), entry.getValue());
        }
        return updated;
    }

    private BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
