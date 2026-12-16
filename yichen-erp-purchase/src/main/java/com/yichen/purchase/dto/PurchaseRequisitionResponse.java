package com.yichen.purchase.dto;

import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.entity.PurchaseRequisitionItem;
import lombok.Data;

import java.util.List;

/** 请购单响应（头 + 明细） */
@Data
public class PurchaseRequisitionResponse {

    private PurchaseRequisition requisition;

    private List<PurchaseRequisitionItem> items;

    /** 物料编码/名称/单位，页面直接展示，不用再查一次 */
    private List<MaterialView> materials;

    @Data
    public static class MaterialView {
        private Long id;
        private String code;
        private String name;
        private String unit;
    }

    public static PurchaseRequisitionResponse of(PurchaseRequisition requisition,
                                                 List<PurchaseRequisitionItem> items,
                                                 List<MaterialView> materials) {
        PurchaseRequisitionResponse resp = new PurchaseRequisitionResponse();
        resp.setRequisition(requisition);
        resp.setItems(items);
        resp.setMaterials(materials);
        return resp;
    }
}
