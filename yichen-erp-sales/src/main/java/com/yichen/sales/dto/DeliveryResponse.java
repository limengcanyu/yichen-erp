package com.yichen.sales.dto;

import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import lombok.Data;

import java.util.List;

/**
 * 销售出库单响应 DTO（头 + 明细）
 */
@Data
public class DeliveryResponse {
    private SalesDelivery delivery;
    private List<SalesDeliveryItem> items;

    public static DeliveryResponse of(SalesDelivery delivery, List<SalesDeliveryItem> items) {
        DeliveryResponse resp = new DeliveryResponse();
        resp.setDelivery(delivery);
        resp.setItems(items);
        return resp;
    }
}
