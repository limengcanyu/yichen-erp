package com.yichen.sales.dto;

import com.yichen.sales.entity.SalesReturn;
import com.yichen.sales.entity.SalesReturnItem;
import lombok.Data;

import java.util.List;

/**
 * 销售退货单响应 DTO（头 + 明细），与 {@code DeliveryResponse} 同形
 */
@Data
public class SalesReturnResponse {

    private SalesReturn order;
    private List<SalesReturnItem> items;

    public static SalesReturnResponse of(SalesReturn order, List<SalesReturnItem> items) {
        SalesReturnResponse resp = new SalesReturnResponse();
        resp.setOrder(order);
        resp.setItems(items);
        return resp;
    }
}
