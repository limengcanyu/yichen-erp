package com.yichen.report.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 存货库龄明细行（M72）：一行 = 一个 {@code (物料, 仓库, 批次)} 结存键。
 *
 * <p>层不拆成行（设计 D8）：一个键的结存可能由「3 个月前进的 100 件 + 昨天进的 200 件」构成，
 * 拆行会让同一批次出现多行、数量重复计数。层放在 {@link #ageDetail} 里，主列只给
 * {@code oldestAgeDays ~ newestAgeDays} 区间。</p>
 */
@Data
public class StockAgingRow {
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;
    private Long warehouseId;
    private String warehouseName;
    private String batchNo;

    /** 结存数量（非限制桶，来自 {@code inv_stock.quantity}） */
    private BigDecimal stockQty;
    private BigDecimal costPrice;
    /** 金额 = 结存数量 × 当前加权平均单价 */
    private BigDecimal amount;

    /** 只读展示：质检 / 冻结 / 锁定三个桶的数量，不进库龄、不进金额（设计 D6） */
    private BigDecimal qcQty;
    private BigDecimal blockedQty;
    private BigDecimal lockedQty;

    /** 最早层的层龄（最保守的「躺了多久」），无任何时间信息时 null */
    private Long oldestAgeDays;
    /** 最新层的层龄 */
    private Long newestAgeDays;
    /** 按量加权的层龄：只对「有时间」的层加权，用于排序「平均躺了多久」 */
    private Long weightedAgeDays;
    /** 最早层所在档位 */
    private String oldestBucket;
    /** 层总数（{@link #ageDetail} 只带最近 20 层） */
    private int layerCount;
    private List<AgingLayer> ageDetail = new ArrayList<>();

    /** 最后一笔消耗类出库日期；从未消耗过为 null */
    private LocalDateTime lastOutDate;
    /** 停用天数 = 今天 − 最后动销日；从未动销取最老层龄；全无时间信息时 null */
    private Long idleDays;
    /** NORMAL / SLOW(≥90) / DEAD(≥180) / UNKNOWN(无任何时间信息) */
    private String idleTag;

    /** 台账数量 − 回放层合计：>0 为台账多（多为历史直改台账），<0 为流水多（多为先出后入） */
    private BigDecimal reconQty;
    /** 出库时 FIFO 队列已空、找不到来源的量 */
    private BigDecimal overIssuedQty;
    private boolean hasNoDateLayer;

    /**
     * 该行<b>完整层</b>按档位的数量（{@code ageDetail} 只带最近 20 层，用它算汇总会漏）。
     *
     * <p>不序列化：前端要的是「六档汇总」（{@code buckets}）与「最近 20 层」（{@code ageDetail}），
     * 把这份中间表也吐出去只会让响应体白白变大。</p>
     */
    @JsonIgnore
    private Map<String, BigDecimal> bucketQtyMap = new LinkedHashMap<>();
}
