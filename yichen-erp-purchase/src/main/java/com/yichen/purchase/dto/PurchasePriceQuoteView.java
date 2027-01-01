package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 采购取价结果（M136，设计 D3 + D7）。
 *
 * <p>{@code source} 四态：
 * <ul>
 *   <li>{@code AGREEMENT}：命中供应商价格协议，{@code agreementId} / {@code agreementPrice} 有值</li>
 *   <li>{@code MATERIAL}：未命中协议，回落物料参考进价 {@code base_material.purchase_price}</li>
 *   <li>{@code NONE}：都没有，{@code price = 0}（前端仍可手填，不阻断开单）</li>
 *   <li>{@code MANUAL}：<b>只出现在已保存的单据行上</b>，取价接口不返回这个值</li>
 * </ul>
 *
 * <p>{@code lastDeals} / {@code avg90d} 是**提示信息，不参与取价**（设计 D7）：
 * 最近一笔常是急单价或试单价，直接当默认价会把异常价扩散成基线。口径与既有「采购价格趋势」报表一致
 * ——取 {@code purchase_receive_item.price}、按 {@code purchase_receive.receive_date}，只认已过账入库单。</p>
 */
@Data
public class PurchasePriceQuoteView {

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

    /** 命中的生效区间（仅 AGREEMENT，界面回显用） */
    private LocalDate validFrom;
    private LocalDate validTo;

    /** 命中物料的参考进价（source=MATERIAL 时给出，便于界面提示「这是参考价」） */
    private BigDecimal materialPrice;

    /** 最近成交：最近若干笔已过账入库行的单价，倒序 */
    private List<Deal> lastDeals = new ArrayList<>();

    /** 近 90 天加权均价（数量为权重）；无成交时为 null，界面显示「无最近成交」 */
    private BigDecimal avg90d;

    /** 加权均价的统计窗口（用于界面标注，避免用户以为是全历史均价） */
    private LocalDate avgFrom;
    private LocalDate avgTo;

    /** 一笔历史成交 */
    @Data
    public static class Deal {
        private LocalDate date;
        private BigDecimal price;
        private BigDecimal quantity;
        private Long supplierId;
        private String supplierName;
    }
}
