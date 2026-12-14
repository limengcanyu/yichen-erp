package com.yichen.purchase.dto;

import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import lombok.Data;

import java.util.List;

/**
 * 采购订单响应 DTO（头 + 明细）
 */
@Data
public class PurchaseOrderResponse {
    private PurchaseOrder order;
    private List<PurchaseOrderItem> items;

    public static PurchaseOrderResponse of(PurchaseOrder order, List<PurchaseOrderItem> items) {
        PurchaseOrderResponse resp = new PurchaseOrderResponse();
        resp.setOrder(order);
        resp.setItems(items);
        return resp;
    }
}
