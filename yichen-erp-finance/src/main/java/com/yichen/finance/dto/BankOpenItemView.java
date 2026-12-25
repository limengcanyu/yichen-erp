package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 一条未达账项（M82）。两侧统一结构，靠 {@link #side} 区分。
 *
 * <p><b>三条归因标记只做可判定事实</b>（D4），猜不出来的不做：
 * <ul>
 *   <li>{@code PAIRABLE}：相反侧有同方向、同额（两位小数）未达项 → 现在就能到 M81 勾对</li>
 *   <li>{@code SUSPECT_DUPLICATE}：同侧存在同方向、同额的另一条 → 疑似重复录入</li>
 *   <li>{@code AGED}：账龄 &gt; 90 天 → 长期挂账，该专项清理</li>
 * </ul>
 * 全部只是提示，看板一处写动作都没有（D5）。</p>
 */
@Data
public class BankOpenItemView {

    public static final String SIDE_BOOK = "BOOK";
    public static final String SIDE_BANK = "BANK";

    public static final String FLAG_PAIRABLE = "PAIRABLE";
    public static final String FLAG_SUSPECT_DUPLICATE = "SUSPECT_DUPLICATE";
    public static final String FLAG_AGED = "AGED";

    /** BOOK（企业侧未达）/ BANK（银行侧未达） */
    private String side;
    /** 企业侧取凭证日期、银行侧取交易日期 */
    private LocalDate date;
    /** 企业侧凭证号 / 银行侧对账单号 */
    private String docNo;
    /** 企业侧分录行号 / 银行侧流水序号 */
    private Integer lineRef;
    private String summary;
    /** 银行侧流水才有对方户名 */
    private String counterparty;
    /** IN（收）/ OUT（支） */
    private String direction;
    /** 正数金额 */
    private BigDecimal amount;

    /** 账龄 = asOf − date（天） */
    private Integer ageDays;
    /** 0-30 / 31-60 / 61-90 / 90+ */
    private String bucket;

    private List<String> flags;
    /** PAIRABLE 时给出对方：{@code BOOK:PZ202612-001#3} 或 {@code BANK:BS202612-001#2} */
    private String pairWith;
    /** SUSPECT_DUPLICATE 时给出同组单号（含自己） */
    private List<String> duplicateGroup;

    /** 首次出现在未达集合的期间（该账户已确认期间里最早的；≤ 24 期） */
    private String firstSeenPeriod;
    /** 从 firstSeenPeriod 到 asOf 共挂了几个已确认期间 */
    private Integer periodsOutstanding;

    /** 行 id（配对与「首次出现期间」追踪的身份键，两侧各自唯一） */
    private Long lineId;
}
