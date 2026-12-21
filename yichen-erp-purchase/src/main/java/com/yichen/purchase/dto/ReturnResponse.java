package com.yichen.purchase.dto;

import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.entity.PurchaseReturnItem;
import lombok.Data;

import java.util.List;

/**
 * 采购退货单响应 DTO（头 + 明细）
 */
@Data
public class ReturnResponse {
    private PurchaseReturn order;
    private List<PurchaseReturnItem> items;

    public static ReturnResponse of(PurchaseReturn order, List<PurchaseReturnItem> items) {
        ReturnResponse resp = new ReturnResponse();
        resp.setOrder(order);
        resp.setItems(items);
        return resp;
    }
}
