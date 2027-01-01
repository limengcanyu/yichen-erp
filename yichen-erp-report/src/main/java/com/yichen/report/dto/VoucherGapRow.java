package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 单据级缺口的一行（M57）：一张业务单在库存流水侧与存货凭证侧的对照。
 *
 * <p>金额方向固定为 {@code diff = glAmount − invAmount}（<b>总账 − 库存</b>），
 * 与估值页的 {@code bookedVariance} 同向——同一个「不平」在两处不换符号（AGENTS.md 坑 58/80 的那类坑）。
 */
@Data
public class VoucherGapRow {

    /** MISSING / VOIDED / AMOUNT_DIFF / ORPHAN / UNKEYED */
    private String status;

    private String statusName;

    /** 业务族（生产、采购入库……），见 {@code VoucherBizFamily} */
    private String family;
    private String familyName;

    /** 流水侧或凭证侧的业务类型码（两侧不同名时以流水侧为准） */
    private String bizType;
    /** 无单号汇总行为 null */
    private Long bizId;
    private String bizNo;

    /** 库存流水带符号金额（入 +、出 −） */
    private BigDecimal invAmount;
    /** 凭证金额（只算 POSTED） */
    private BigDecimal glAmount;
    /** 总账 − 库存 */
    private BigDecimal diff;

    /** 凭证号（多张时逗号分隔；无凭证为 null） */
    private String voucherNos;
    /** 凭证状态；无凭证为 null，作废为 VOID */
    private String voucherStatus;

    /** 流水行数（同一单据拆多行时 > 1） */
    private Long invLineCount;

    /**
     * 是否可重记账（M131）：只有 {@code MISSING}（库存动了、凭证没出）与 {@code VOIDED}
     * （凭证作废、库存没回滚）这两类是「凭证载体缺了」才修得了。
     *
     * <p>{@code AMOUNT_DIFF}（金额对不上）与 {@code ORPHAN}（凭证没有流水）是业务数据本身有问题，
     * 重记账修不了，界面上不能给按钮——给按钮等于教人拿补账掩盖差异。</p>
     */
    private Boolean repairable;

    /** 已重记账时给新凭证号（幂等键是 {@code biz_no + "-REBOOK"}，M131） */
    private String rebookedVoucherNo;
}
