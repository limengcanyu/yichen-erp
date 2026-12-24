package com.yichen.inventory.dto;

import lombok.Data;

import java.util.List;

/**
 * 序列号处置单创建/修改请求（M70）：明细只传 serialId，物料与序列号由后端按档案回填。
 */
@Data
public class SerialDisposalRequest {

    /** SCRAP 报废 / CONCEDE 让步接收 */
    private String disposalType;

    private Long warehouseId;

    /** 处置原因（必填）：报废或让步的责任说明 */
    private String reason;

    private String remark;

    private List<Item> items;

    @Data
    public static class Item {
        private Long serialId;
        private String remark;
    }
}
