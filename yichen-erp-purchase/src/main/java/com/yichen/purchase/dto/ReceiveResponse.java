package com.yichen.purchase.dto;

import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import lombok.Data;

import java.util.List;

/**
 * 采购入库单响应 DTO（头 + 明细）
 */
@Data
public class ReceiveResponse {
    private PurchaseReceive receive;
    private List<PurchaseReceiveItem> items;

    public static ReceiveResponse of(PurchaseReceive receive, List<PurchaseReceiveItem> items) {
        ReceiveResponse resp = new ReceiveResponse();
        resp.setReceive(receive);
        resp.setItems(items);
        return resp;
    }
}
