package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 在制差异分层（M126，见 {@code docs/wip-diff-attribution-design.md}）。
 *
 * <p>{@code wipDiff} 是一个净额，光看它没法处理。这一块把净额拆成三份能指到具体笔数的成分：
 * <ul>
 *   <li>{@link #revaluationVoucherGap}：重估「凭证 vs 流水」差（正数 = 凭证在 5002 上多记了贷方），</li>
 *   <li>{@link #subjectLegacyAmount}：重估的对方科目被记到 5001（M86 前的旧口径，存量），</li>
 *   <li>{@link #receiptSplitMirror}：完工「该拆没拆」的镜像差，对合计恒为 0（见 {@link #receiptSplitMirror} 说明）。</li>
 * </ul>
 *
 * <p><b>硬约束</b>：{@code explained} 必须恒等于 {@code wipDiff}、{@code residual} 必须为 0。
 * 不为 0 说明分层漏了一类，是测试要红的条件，不是「允许有残差」的软提示。
 */
@Data
public class ProductionCostWipDiffBreakdownView {

    /** 凭证 5002 净额（贷 − 借，{@code COST_ADJUST}）− 流水重估净额；正数表示凭证比流水多记贷方 */
    private BigDecimal revaluationVoucherGap = BigDecimal.ZERO;

    /** {@code COST_ADJUST} 凭证里记到 5001 的借方合计（M86 前旧口径，真机 7.40 / 1 笔） */
    private BigDecimal subjectLegacyAmount = BigDecimal.ZERO;

    /**
     * 完工拆行镜像 = Σ(完工工费段) − Σ(凭证 {@code PROD_RECEIPT} 贷 5002)。
     *
     * <p>完工流水带上材料分项时，凭证本应把工费段贷 5002；分项若是事后回填的（M125 重估时
     * {@code stampBreakdownOnReceipts} 擦上去），记账当时凭证整额贷了 5001，两边就差这一段。
     * 这一对差额在 5001 / 5002 上正负互抵，<b>不改变 {@code wipDiff} 合计</b>，
     * 只让两行的 {@code diff} 各自虚高一段——所以报表把两行的 should 各加回这一段，
     * 让 {@code diff} 恢复成纯账务差。
     *
     * <p>必须减掉「凭证已拆的部分」：只按流水算会让 M86 之后的新完工（凭证已拆行）被重复计一次镜像。
     */
    private BigDecimal receiptSplitMirror = BigDecimal.ZERO;

    /** 分层能解释掉的部分 = {@code subjectLegacyAmount − revaluationVoucherGap}，应恒等于 {@code wipDiff} */
    private BigDecimal explained = BigDecimal.ZERO;

    /** 未解释残差 = {@code wipDiff − explained}，必须为 0 */
    private BigDecimal residual = BigDecimal.ZERO;
}
