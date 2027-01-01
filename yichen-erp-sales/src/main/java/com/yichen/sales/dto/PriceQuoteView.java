package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 取价结果（M135，设计 D3）。
 *
 * <p>{@code source} 四态：
 * <ul>
 *   <li>{@code AGREEMENT}：命中客户价格协议，{@code agreementId} / {@code agreementPrice} 有值</li>
 *   <li>{@code MATERIAL}：未命中协议，回落物料参考价 {@code base_material.sale_price}</li>
 *   <li>{@code NONE}：都没有，{@code price = 0}（前端仍可手填，不阻断开单）</li>
 *   <li>{@code MANUAL}：<b>只出现在已保存的单据行上</b>，取价接口不返回这个值</li>
 * </ul>
 */
@Data
public class PriceQuoteView {

    public static final String AGREEMENT = "AGREEMENT";
    public static final String MATERIAL = "MATERIAL";
    public static final String MANUAL = "MANUAL";
    public static final String NONE = "NONE";

    private BigDecimal price;
    private String source;

    /** 命中的协议行 id（仅 AGREEMENT） */
    private Long agreementId;

    /** 命中的协议价（仅 AGREEMENT）；单据行上也用它做「为什么没按协议价」的快照 */
    private BigDecimal agreementPrice;

    /** 命中的档位下界与生效区间（仅 AGREEMENT，界面回显用） */
    private BigDecimal minQty;
    private LocalDate validFrom;
    private LocalDate validTo;

    /** 命中物料的参考价（source=MATERIAL 时给出，便于界面提示「这是参考价」） */
    private BigDecimal materialPrice;
}
