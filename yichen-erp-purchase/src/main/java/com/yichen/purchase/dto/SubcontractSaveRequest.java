package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 委外加工单保存请求（M60）：全量替换成品行与组件行，只在 DRAFT/REJECTED 允许 */
@Data
public class SubcontractSaveRequest {

    private Long supplierId;
    private Long warehouseId;
    private LocalDate subcontractDate;
    private String remark;
    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        /** 加工费单价（不含税，全系统统一口径） */
        private BigDecimal unitPrice;
        private String remark;
        private List<Component> components = new ArrayList<>();
    }

    @Data
    public static class Component {
        private Long materialId;
        /** 单位用量：每加工 1 件成品要耗多少组件 */
        private BigDecimal qtyPerUnit;
        private String remark;
    }
}
