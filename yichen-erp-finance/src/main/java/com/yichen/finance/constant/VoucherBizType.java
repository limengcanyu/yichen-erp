package com.yichen.finance.constant;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 凭证业务类型字典（M74）：**凭证 {@code fin_voucher.biz_type} 中文名的唯一来源**。
 *
 * <p>为什么要放在后端（{@code docs/general-ledger-design.md} D14）：</p>
 * <ul>
 *   <li>这份字典原先只存在于前端 {@code views/finance/VoucherList.vue} 的 {@code BIZ_LABELS}（22 项），
 *       而真机凭证表实际有 24 项，其中 5 项（{@code INV_CHECK} / {@code MANUAL_ADJUST} /
 *       {@code INV_SERIAL_DISPOSAL} / {@code PROD_RECEIPT} / {@code PROD_ISSUE}）一直以原始码显示——
 *       AGENTS.md 坑 61 的第 N 次复现；</li>
 *   <li>bizType 是后端产生的，字典放后端后新增类型只改这一处，前端（凭证列表 + 明细账）自动有中文名；</li>
 *   <li>{@link #labelOf(String)} 对未知 code <b>回退原始码</b>，永不抛异常——字典漏项最多显示难看，不会 500。</li>
 * </ul>
 *
 * <p><b>新增凭证 bizType 时，这里必须同步加一项</b>（{@code LedgerTest.bizTypesCoverDatabase} 会用测试库里
 * 实际出现过的 bizType 反向校验，漏了会红）。</p>
 *
 * <p>注意 {@code MES_WORK_ORDER} <b>不在此表</b>：它是 {@code inv_transaction.biz_type}（库存流水），
 * 不是凭证业务类型，见 {@code InvCostAdjustService:317}。</p>
 */
public enum VoucherBizType {

    PURCHASE_RECEIVE("采购入库"),
    PURCHASE_RETURN("采购退货"),
    SALES_DELIVERY("销售出库"),
    SALES_RETURN("销售退货"),
    RECEIPT("收款核销"),
    PAYMENT("付款核销"),
    SETTLE_REVERSAL("核销冲销"),
    PREPAYMENT("预付货款"),
    PREPAYMENT_REVERSAL("预付作废"),
    PURCHASE_SUBCONTRACT_ISSUE("委外发料"),
    PURCHASE_SUBCONTRACT_RECEIPT("委外收货"),
    PURCHASE_SUBCONTRACT_RETURN("委外退料"),
    PERIOD_CLOSING("期末结转"),
    YEAR_CLOSING("年度结转"),
    OPENING("期初余额"),
    ARAP_OPENING("期初往来"),
    ASSET_ACQUISITION("资产购置"),
    ASSET_DEPRECIATION("计提折旧"),
    ASSET_DISPOSAL("资产处置"),
    OVERHEAD_COLLECT("制造费用归集"),
    OVERHEAD_ALLOC("制造费用分配"),
    COST_ADJUST("成本重估"),
    STOCK_OPENING("库存期初"),
    INV_CHECK("盘点盈亏"),
    MANUAL_ADJUST("库存修正"),
    INV_SERIAL_DISPOSAL("序列号处置"),
    INVENTORY_IMPAIRMENT("存货跌价"),
    PROD_RECEIPT("生产完工"),
    PROD_ISSUE("生产领料"),
    /**
     * M86 生产成本口径订正：把历史完工积在 5001 的贷方余额一次性搬到 5002
     * （{@code docs/receipt-cost-split-design.md} D6）。单独立码而不是复用 {@link #PROD_RECEIPT}——
     * 它不是某张生产单据的记账，是财务对成本口径的人工调整，明细账上必须一眼能认出这笔是「订正」。
     */
    PROD_SPLIT_FIX("生产成本口径订正"),
    EXPENSE_CLAIM("费用报销"),
    EXPENSE_PAYMENT("报销付款"),
    EXPENSE_CLAIM_REVERSAL("费用报销红冲"),
    EXPENSE_PAYMENT_REVERSAL("报销付款红冲"),
    /**
     * M79 应收票据三个动作。收票本身复用 {@link #RECEIPT}（它是「收款核销」这个大类，
     * 具体方式是票据还是现金由 {@code fin_settlement.method} 区分），背书复用 {@link #PAYMENT}；
     * 只有托收 / 贴现 / 拒付是「票据独有」的凭证类型，单独立码——
     * 否则报表上「票据托收」会被读成「收款核销」，与现金收款混在一起。
     */
    BILL_COLLECT("票据托收"),
    BILL_DISCOUNT("票据贴现"),
    BILL_DISHONOR("票据拒付"),
    /**
     * M80 应付票据三项。与 M79 的镜像关系：开票对应「收票」（都是票进来/出去那一步），
     * 但开票<b>不能</b>复用 {@link #PAYMENT}——PAYMENT 的中文是「付款核销」，
     * 而开票那一刻没有任何现金动，明细账上读成付款核销会让财务去银行流水里找一笔不存在的付款。
     */
    BILL_ISSUE("票据开立"),
    BILL_PAY("票据付款"),
    BILL_PAYABLE_DISHONOR("票据退票"),
    /**
     * M101 付款批：一张单号对应**一次实际付款**，借方 2202 按应付逐行、贷方 1001/1002 一行合计。
     * <p>不能复用 {@link #PAYMENT}——PAYMENT 的中文是「付款核销」，而它的 {@code biz_id} 语义是
     * 「一条 fin_settlement 行」，与「一个付款批」是两种粒度；混用会让明细账上分不清
     * 「这笔是手工单张核销」还是「这笔是批次汇总」，也让 {@code ArapService} 的凭证反查走错分支。
     */
    PAYMENT_RUN("批量付款"),
    PAYMENT_RUN_REVERSAL("批量付款红冲"),
    /**
     * M102 收款批：与 {@link #PAYMENT_RUN} 镜像（一次到账 = 一张单号 = 一张凭证），
     * 不能复用 {@link #RECEIPT}——那个的 {@code biz_id} 是「一条 fin_settlement 行」，
     * 与「一个收款批」是两种粒度。
     */
    RECEIPT_RUN("批量收款"),
    RECEIPT_RUN_REVERSAL("批量收款红冲"),
    /**
     * M104 采购发票价差：发票结清时「发票累计额 − 暂估应付额」的差额进 1404 材料成本差异。
     * <p>{@code biz_id} 是<b>发票</b> id；红字票各自记自己的反向差额（正/负号已含在分录方向里），
     * 所以红字票复用本类型即可。而<b>作废</b>动的是同一张票，它已经有一张本类型凭证，
     * 幂等会把它原样返回 → 必须用 {@link #INVOICE_PRICE_DIFF_REVERSAL} 才能发出反向凭证。
     */
    INVOICE_PRICE_DIFF("采购发票价差"),
    INVOICE_PRICE_DIFF_REVERSAL("采购发票价差红冲"),
    /**
     * M105 材料成本差异期末分摊：把 1404 余额按本期存货消耗比例转 6401
     * （{@code docs/price-diff-alloc-design.md}）。它既不是某张单据的记账，也不是 5002 的批次级重估，
     * 明细账上必须一眼认得出「这是期末分摊」，所以单独立码。
     */
    PRICE_DIFF_ALLOC("材料成本差异分摊"),
    /**
     * M105 分摊反做。<b>不能复用 {@link #PRICE_DIFF_ALLOC}</b>：bizId 是同一张分摊单，
     * {@code FinanceService.post} 的幂等键 {@code bizType + bizId} 会把结转那张凭证原样返回，
     * 反向凭证发不出去（AGENTS 坑 206，M104 作废时刚踩过）。
     */
    PRICE_DIFF_ALLOC_REVERSAL("材料成本差异分摊反做"),
    /**
     * M142 应收坏账准备计提：账龄四档金额 × 比例算目标准备，与 1231 余额的差额补提（借 6702/贷 1231）
     * 或冲回（反向）。单独立码而不是复用 {@link #INVENTORY_IMPAIRMENT}——存货跌价与应收坏账是两个对象、
     * 两套取数，明细账上必须一眼分得清。
     */
    BAD_DEBT_PROVISION("坏账准备计提"),
    /**
     * M142 计提作废红冲。<b>不能复用 {@link #BAD_DEBT_PROVISION}</b>：bizId 是同一张计提单，
     * {@code FinanceService.post} 的幂等键 {@code bizType + bizId} 会把计提那张凭证原样返回，
     * 反向凭证发不出去（AGENTS 坑 206）。
     */
    BAD_DEBT_PROVISION_REVERSAL("坏账准备计提作废"),
    /**
     * M148 附加税费计提：按应纳增值税额计提城建税 / 教育费附加 / 地方教育附加
     * （借 6403 合计 / 贷 2221-03、2221-04、2221-05）。单独立码而不是复用 {@link #BAD_DEBT_PROVISION}——
     * 基数取自增值税申报底稿，明细账上看不出「这是附加税」就得回去查表。
     */
    SURCHARGE_PROVISION("附加税费计提"),
    /**
     * M148 计提作废红冲。<b>不能复用 {@link #SURCHARGE_PROVISION}</b>：bizId 是同一张计提单，
     * 幂等键会把计提那张凭证原样返回（AGENTS 坑 206）。
     */
    SURCHARGE_PROVISION_REVERSAL("附加税费计提作废"),
    /**
     * M149 增值税月末结转：把 2221-01 进项与 2221-02 销项轧差转入 2221-06 未交增值税
     * （借 2221-02 销项净 / 贷 2221-01 进项净 / 差额记 2221-06，留抵时差额在借方）。
     *
     * <p><b>这个 bizType 必须进 M147 申报底稿的排除清单</b>：底稿读 2221-01/02 的期间借贷发生额，
     * 结转凭证正好冲的是这两个科目，不排除会让当期销项净额变 0（AGENTS 坑 67 同源）。
     */
    VAT_TRANSFER("增值税月末结转"),
    /** M149 结转作废红冲（坑 206：bizId 相同，复用会让原凭证被原样返回） */
    VAT_TRANSFER_REVERSAL("增值税月末结转作废"),
    /**
     * M149 税款缴纳：借 2221-06 未交增值税 + 2221-03/04/05 附加税 / 贷 1001|1002。
     * 金额来自科目余额而不是单据金额——计提（该提多少）与实际缴纳（付出去多少）本来可以不一一对应。
     */
    TAX_PAYMENT("税款缴纳"),
    /** M149 缴纳作废红冲 */
    TAX_PAYMENT_REVERSAL("税款缴纳作废"),
    /**
     * M150 企业所得税季度预缴：借 6801 所得税费用 / 贷 2221-07 应交企业所得税。
     *
     * <p>这是 6801 的第一条记账来源（V59 种下科目时只有格子没有分录），也是利润表
     * 「三、利润总额 → 减：所得税费用 → 四、净利润」这一段的唯一入口。
     *
     * <p><b>不进增值税底稿排除清单</b>：它不碰 2221-01/02，与 M149 的结转/缴纳是两回事。
     */
    INCOME_TAX_PROVISION("企业所得税预缴"),
    /** M150 预缴作废红冲（坑 206：bizId 相同，复用会让原凭证被原样返回） */
    INCOME_TAX_PROVISION_REVERSAL("企业所得税预缴作废");

    private final String label;

    VoucherBizType(String label) {
        this.label = label;
    }

    public String getCode() {
        return name();
    }

    public String getLabel() {
        return label;
    }

    private static final Map<String, String> LABELS;

    static {
        Map<String, String> map = new LinkedHashMap<>();
        for (VoucherBizType type : values()) {
            map.put(type.name(), type.label);
        }
        LABELS = Map.copyOf(map);
    }

    /** 未知 code 回退原码（不抛异常）；null/blank 返回 null 由调用方决定兜底 */
    public static String labelOf(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return LABELS.getOrDefault(code, code);
    }

    /** 按声明顺序输出字典，供 {@code GET /finance/voucher-biz-types} */
    public static List<VoucherBizType> all() {
        return Arrays.asList(values());
    }

    /**
     * 「背后有业务载体」的凭证族（M131）：冲掉它们的凭证，业务侧不会跟着回滚，
     * 于是账上少一笔、库里那批货还在（真机 7 张采购入库 73.50 × 7 = 514.50 静默差）。
     *
     * <p>{@link com.yichen.finance.service.FinanceService#voidVoucher} 对这些类型直接拒绝，
     * 要求走单据作废/反做入口。判据是「有没有业务载体」而不是「是不是自动凭证」——
     * 手工凭证、期末结转、票据、资产、往来核销都没有库存载体，仍可冲销。</p>
     *
     * <p><b>新增一个「单据直接触发」的凭证族时，这里必须加一行</b>，否则新族又能被裸冲销。</p>
     */
    public static final Set<String> CARRIER_BIZ_TYPES = Set.of(
            PURCHASE_RECEIVE.name(),
            PURCHASE_RETURN.name(),
            SALES_DELIVERY.name(),
            SALES_RETURN.name(),
            PURCHASE_SUBCONTRACT_ISSUE.name(),
            PURCHASE_SUBCONTRACT_RECEIPT.name(),
            PURCHASE_SUBCONTRACT_RETURN.name(),
            STOCK_OPENING.name(),
            INV_CHECK.name(),
            MANUAL_ADJUST.name(),
            INV_SERIAL_DISPOSAL.name(),
            COST_ADJUST.name(),
            PROD_RECEIPT.name(),
            PROD_ISSUE.name(),
            PROD_SPLIT_FIX.name());
    // OVERHEAD_COLLECT / OVERHEAD_ALLOC 刻意不在此列：它们的「载体」就是费用归集单本身，
    // 撤销归集的语义是「连同归集单一起退」（OverheadService 走 OverheadVoucherPort 成对撤），
    // 不是裸冲凭证；而且缺口台账也不拿这两族对账。放进来会把「撤销归集」直接拦死。

    public static boolean hasBusinessCarrier(String code) {
        return code != null && CARRIER_BIZ_TYPES.contains(code);
    }
}
