package com.yichen.sales.dto;

import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import lombok.Data;

import java.util.List;

/**
 * 销售订单响应 DTO（头 + 明细）
 */
@Data
public class SalesOrderResponse {
    private SalesOrder order;
    private List<SalesOrderItem> items;

    public static SalesOrderResponse of(SalesOrder order, List<SalesOrderItem> items) {
        SalesOrderResponse resp = new SalesOrderResponse();
        resp.setOrder(order);
        resp.setItems(items);
        return resp;
    }
}
