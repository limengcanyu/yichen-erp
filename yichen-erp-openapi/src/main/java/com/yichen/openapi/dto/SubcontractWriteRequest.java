package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 开放平台委外加工单推送入参（M118）：MES 一个工单的一个委外工序 → ERP 一张委外单。
 *
 * <p>externalNo（MES 工单号）+ sourceRef（工序序号）是业务键，同一组合只会有一张单；
 * idempotencyKey 防网络重试，两者都要给。</p>
 */
@Data
public class SubcontractWriteRequest {

    private String idempotencyKey;

    /** MES 工单号（WOxxxx），落 external_no */
    private String externalNo;

    /** 来源类型，本期只接受 MES_WO，缺省按 MES_WO */
    private String sourceType;

    /** MES 工序序号（如 030），落 source_ref */
    private String sourceRef;

    private Long supplierId;

    private Long warehouseId;

    private LocalDate subcontractDate;

    private String remark;

    private List<Item> items = new ArrayList<>();

    @Data
    public static class Item {
        /** 成品（委外工序的产出物）；MES 侧传的是自己的物料 ID，填了 materialCode 时 ERP 按编码兜底 */
        private Long materialId;
        /** 成品物料编码（M121 真机：MES 与 ERP 的物料 ID 不同源，只有编码同源） */
        private String materialCode;
        private BigDecimal quantity;
        /** 加工费单价（不含税） */
        private BigDecimal unitPrice;
        private String remark;
        private List<Component> components = new ArrayList<>();
    }

    @Data
    public static class Component {
        /** 我方供料；同理可用 materialCode 兜底 */
        private Long materialId;
        private String materialCode;
        /** 单位用量：每加工 1 件成品要耗多少 */
        private BigDecimal qtyPerUnit;
        private String remark;
    }
}
