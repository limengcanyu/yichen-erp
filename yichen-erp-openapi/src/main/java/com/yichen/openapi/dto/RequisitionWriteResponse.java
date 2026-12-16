package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 开放平台请购单推送结果 */
@Data
public class RequisitionWriteResponse {

    /** ERP 请购单号 PR... */
    private String bizNo;

    private String externalNo;

    private String status;

    private Integer lineCount;

    private BigDecimal totalAmount;

    /** 命中幂等缓存时为 true，表示这次没有新建单据 */
    private Boolean idempotent;
}
