package com.yichen.sales.dto;

import com.yichen.sales.entity.SalesQuotation;
import com.yichen.sales.entity.SalesQuotationItem;
import lombok.Data;

import java.util.List;

/**
 * 销售报价单响应 DTO（头 + 明细，M48）
 */
@Data
public class QuotationResponse {
    private SalesQuotation quotation;
    private List<SalesQuotationItem> items;

    public static QuotationResponse of(SalesQuotation quotation, List<SalesQuotationItem> items) {
        QuotationResponse resp = new QuotationResponse();
        resp.setQuotation(quotation);
        resp.setItems(items);
        return resp;
    }
}
