package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 固定资产卡片新建/修改入参（M39）。
 * <p>启用时才需要的 inServiceDate 也放这里，供 POST /finance/assets/{id}/activate 使用。
 */
@Data
public class AssetRequest {

    private String assetName;
    /** HOUSE / MACHINE / VEHICLE / ELECTRONIC / FURNITURE / OTHER */
    private String assetCategory;
    private String spec;
    private Long deptId;
    private String deptName;
    private String location;
    /** PURCHASE / SELF_BUILT / INVEST / DONATE（仅描述，不分支记账） */
    private String acquireType;
    private LocalDate acquireDate;
    private BigDecimal originalValue;
    /** 0~1，默认 0.05 */
    private BigDecimal residualRate;
    private Integer usefulLifeMonths;
    private Long supplierId;
    private String supplierName;
    private String externalNo;
    private String remark;
    /** 启用日期（启用接口用，缺省取今天） */
    private LocalDate inServiceDate;
}
