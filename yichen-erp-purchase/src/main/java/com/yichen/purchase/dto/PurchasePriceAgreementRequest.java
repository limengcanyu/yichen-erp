package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 供应商价格协议保存请求（M136）。
 *
 * <p>不含 {@code status}：启停走单独接口（{@code POST /{id}/status}），避免「改价顺手把停用的行改回启用」。</p>
 */
@Data
public class PurchasePriceAgreementRequest {

    private Long supplierId;
    private Long materialId;

    /** 不含税单价，必须 >= 0 */
    private BigDecimal price;

    /** 生效起点，可空（= 无起点） */
    private LocalDate validFrom;

    /** 生效终点（含），可空（= 无终点）；不得早于 validFrom */
    private LocalDate validTo;

    private String remark;
}
