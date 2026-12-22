package com.yichen.purchase.dto;

import com.yichen.purchase.entity.PurchaseQuotation;
import com.yichen.purchase.entity.PurchaseQuotationItem;
import lombok.Data;

import java.util.List;

/**
 * 采购报价单响应 DTO（头 + 明细，M49）
 */
@Data
public class PurchaseQuotationResponse {
    private PurchaseQuotation quotation;
    private List<PurchaseQuotationItem> items;

    public static PurchaseQuotationResponse of(PurchaseQuotation quotation, List<PurchaseQuotationItem> items) {
        PurchaseQuotationResponse resp = new PurchaseQuotationResponse();
        resp.setQuotation(quotation);
        resp.setItems(items);
        return resp;
    }
}
