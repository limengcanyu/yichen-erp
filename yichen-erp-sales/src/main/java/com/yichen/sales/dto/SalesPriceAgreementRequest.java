package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 客户价格协议保存请求（M135）。
 *
 * <p>不含 {@code status}：启停走单独接口（{@code POST /{id}/status}），避免「改价顺手把停用的行改回启用」。</p>
 */
@Data
public class SalesPriceAgreementRequest {

    private Long customerId;
    private Long materialId;

    /** 本档数量下界（含），必须 > 0；不填按 1 处理 */
    private BigDecimal minQty;

    private BigDecimal price;

    /** 生效起点，可空（= 无起点） */
    private LocalDate validFrom;

    /** 生效终点（含），可空（= 无终点）；不得早于 validFrom */
    private LocalDate validTo;

    private String remark;
}
