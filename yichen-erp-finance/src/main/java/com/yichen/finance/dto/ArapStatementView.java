package com.yichen.finance.dto;

import com.yichen.common.spi.PartnerProfile;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 往来对账单（M83）：三段式视图 —— 期初余额 → 本期逐笔往来 → 期末余额，附期末未结清单。
 *
 * <p>口径见 {@code docs/arap-statement-design.md}。五个最容易改坏的地方：</p>
 * <ol>
 *   <li>{@code beginBalance} 是 {@code from − 1} 的<b>时点值</b>，不是今天的值：靠
 *       {@code amountAt(t) = 当前 amount + 该日之后发生的冲减} 倒推（D1/D6）。</li>
 *   <li>{@code diff = endBalance − 按时点重放的期末余额}，正常恒为 0；不为 0 要显示而不是抹平，
 *       它是「有一类调整没留痕 / 核销时点算错」的唯一信号（D3，坑 73 同原则）。</li>
 *   <li>汇总用<b>「增加 / 减少」</b>而不是「借 / 贷」：应收的「增加」在借方、应付的「增加」在贷方，
 *       若字段直接叫 {@code periodDebit}，应付侧「冲减 + 核销」全在借方，两个子项就无处安放。
 *       页面的列名由 {@link #increaseSide} 决定（明细行仍用真实借贷两列）。</li>
 *   <li>{@code periodIncrease = periodIncreaseBiz + periodIncreaseReverse}，
 *       {@code periodDecrease = periodDecreaseAdjust + periodDecreaseSettle}。</li>
 *   <li>{@code endBalance} 必须等于 {@code openTotal}：余额就是未结之和（D15，测试 T12 锁）。</li>
 * </ol>
 */
@Data
public class ArapStatementView {

    public static final String TYPE_RECEIVABLE = "RECEIVABLE";
    public static final String TYPE_PAYABLE = "PAYABLE";
    /** 应收侧「增加」在借方 */
    public static final String SIDE_DEBIT = "DEBIT";
    /** 应付侧「增加」在贷方 */
    public static final String SIDE_CREDIT = "CREDIT";

    /** RECEIVABLE / PAYABLE */
    private String type;
    /** 抬头信息：查不到主数据时为 null，页面降级显示（D9） */
    private PartnerProfile partner;
    private LocalDate from;
    private LocalDate to;
    /** 生成时间：打印到抬头，客户据此知道这份单是什么时候打的 */
    private LocalDateTime generatedAt;

    /** 期初余额（from − 1 的时点余额） */
    private BigDecimal beginBalance = BigDecimal.ZERO;
    /** 「增加」落在哪一侧：应收 = DEBIT，应付 = CREDIT（页面据此标列名） */
    private String increaseSide;

    /** 本期增加合计 = 单据发生 + 核销作废回加 */
    private BigDecimal periodIncrease = BigDecimal.ZERO;
    /** 本期增加 · 单据发生 */
    private BigDecimal periodIncreaseBiz = BigDecimal.ZERO;
    /** 本期增加 · 核销作废回加（作废一笔上期核销，余额变回原样） */
    private BigDecimal periodIncreaseReverse = BigDecimal.ZERO;

    /** 本期减少合计 = 冲减 + 核销 */
    private BigDecimal periodDecrease = BigDecimal.ZERO;
    /** 本期减少 · 退货冲减 */
    private BigDecimal periodDecreaseAdjust = BigDecimal.ZERO;
    /** 本期减少 · 核销（收款/付款） */
    private BigDecimal periodDecreaseSettle = BigDecimal.ZERO;

    /** 期末余额 = 期初 + 本期增加 − 本期减少 */
    private BigDecimal endBalance = BigDecimal.ZERO;
    /** 期末余额 − 按时点重放的期末余额；正常恒 0 */
    private BigDecimal diff = BigDecimal.ZERO;

    private List<StatementLineView> lines = new ArrayList<>();
    private List<StatementOpenItemView> openItems = new ArrayList<>();

    /** 期末未结合计（= endBalance） */
    private BigDecimal openTotal = BigDecimal.ZERO;
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    private int overdueCount;
    /** 最老逾期天数（无逾期为 0） */
    private int oldestOverdueDays;
    /** 金额最大的账龄分档（无未结时为 null） */
    private String maxBucket;

    /** 明细或未结清单超上限被截断（合计仍按全量算，D12） */
    private boolean truncated;
    /**
     * 该往来单位存在「remark 里写了冲减、但没有 fin_arap_adjust 流水」的历史单据（D2）：
     * 说明本期发生额是净额口径、少了一行冲减明细。只是提示，不影响任何数字。
     */
    private boolean approximateAdjust;
}
