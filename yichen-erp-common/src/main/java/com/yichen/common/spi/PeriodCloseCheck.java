package com.yichen.common.spi;

import java.time.LocalDate;
import java.util.List;

/**
 * 关账前检查项（M58，设计见 {@code docs/period-close-checklist-design.md}）。
 *
 * <p>方向说明：关账动作在 {@code yichen-erp-finance}，而检查项的真相分散在各模块
 * （未审采购单只有 purchase 认识 {@code pur_*} 表，库存流水口径只有 report 认识
 * {@code TransTypeScope}），业务模块之间又不互相依赖（只依赖 common）。
 * 因此把「检查」做成 SPI，由 finance 侧聚合。</p>
 *
 * <p>两条硬规矩：</p>
 * <ol>
 *   <li>聚合方必须 {@code ObjectProvider.orderedStream()} 遍历，<b>不要</b>
 *       {@code getIfAvailable()}——多实现（{@link #UNREVIEWED_DOC} 有三个模块各报一条）
 *       时它会抛 {@code NoUniqueBeanDefinitionException}（AGENTS.md 坑 53）。</li>
 *   <li>同一个 {@link #code()} 允许多个实现，聚合时按 code 合并、严重级取最严。</li>
 * </ol>
 */
public interface PeriodCloseCheck {

    // ---------------------------------------------------------------- 检查项编码（稳定，不随文案改）

    /** 借贷不平衡的已记账凭证 —— BLOCK：数据损坏，放行没有正当理由 */
    String VOUCHER_UNBALANCED = "VOUCHER_UNBALANCED";
    /** 分录「借贷同时有数」或「两边都为 0」 —— BLOCK：兜底，正常写入已被 FinanceService.post 拦住 */
    String VOUCHER_LINE_ANOMALY = "VOUCHER_LINE_ANOMALY";
    /** 本期草稿凭证（没过账 = 这笔业务没进账） */
    String DRAFT_VOUCHER = "DRAFT_VOUCHER";
    /** 期初库存金额 ≠ 期初凭证存货科目净额 */
    String OPENING_STOCK_MISMATCH = "OPENING_STOCK_MISMATCH";
    /** 本期「应记未记」的库存流水金额（M56） */
    String UNBOOKED_STOCK = "UNBOOKED_STOCK";
    /** 出现未登记记账口径的流水类型（M56） */
    String UNKNOWN_TRANS_TYPE = "UNKNOWN_TRANS_TYPE";
    /** 截至期末的缺口单据：凭证已作废 / 缺凭证（M57） */
    String STOCK_VOUCHER_GAP = "STOCK_VOUCHER_GAP";
    /** 本期有未审核的业务单据（草稿 / 待审），purchase、sales、inventory 各注册一个实现 */
    String UNREVIEWED_DOC = "UNREVIEWED_DOC";
    /** 本期 5101 制造费用有余额没分配（M59-B）：余额留着说明费用没进产品成本 */
    String OVERHEAD_UNALLOCATED = "OVERHEAD_UNALLOCATED";

    /** 本期有存货结存但没生成跌价计提单（M73）：无需计提也要留一张差额为 0 的单据 */
    String IMPAIRMENT_NOT_PROVISIONED = "IMPAIRMENT_NOT_PROVISIONED";

    /**
     * 截至期末 5002 生产成本差异仍有余额（M87）：差异没摊回存货/销售成本，
     * 资负表「存货」里就永远挂着一笔说不清的成本差异（M76 报表的 VARIANCE_UNSETTLED 只是事后看见）。
     */
    String PROD_VARIANCE_UNCLOSED = "PROD_VARIANCE_UNCLOSED";

    /**
     * 截至期末 1404 材料成本差异有余额、且本期没有分摊单（M105）：已销那部分价差本该进 6401，
     * 留着会让「存货」虚高（超支）或虚低（节约）、毛利同时偏离。与 {@link #PROD_VARIANCE_UNCLOSED}
     * 分工不同——5002 走批次级重估、1404 走科目级比例分摊，两种处理不能合并成一项。
     */
    String PRICE_DIFF_UNALLOCATED = "PRICE_DIFF_UNALLOCATED";

    /**
     * 截至期末应收账款有余额、但 1231 坏账准备余额与「按期末账龄重算的目标准备」不一致，且本期无有效计提单（M142）。
     * 与 {@link #IMPAIRMENT_NOT_PROVISIONED} 分工：那一项管存货跌价（1471），这一项管应收（1231），
     * 两个备抵科目、两套取数，不能合并。
     */
    String BAD_DEBT_NOT_PROVISIONED = "BAD_DEBT_NOT_PROVISIONED";

    /**
     * 价税分离不一致（M144）：采购入库行 / 应付的「净额 + 税额 ≠ 含税合计」。
     *
     * <p>为什么 WARN 不是 BLOCK：写入点统一走 {@code TaxSplit}，正常数据不可能不一致；
     * 出现只可能是「有人绕过服务直接改库」或「某个新链路自己拼了拆分」。硬拦会把当月关账卡死在一个数据行上，
     * 而真正要做的是查那行怎么来的——所以提示 + 允许填原因放行。
     */
    String TAX_SPLIT_INCONSISTENT = "TAX_SPLIT_INCONSISTENT";

    /**
     * 本期应纳增值税为正、但没计提附加税费（M148）：城建税与两项教育费附加按应纳额比例计征，
     * 计提了才有 6403 税金及附加，不提醒就永远漏掉一笔费用（利润表高估利润、负债低估）。
     *
     * <p>判据是「<b>基数对不对</b>」而不是「有没有单」：已计提但应纳额在那之后变了（新增出库/退货），
     * 基数与当期应纳不一致同样要重提——这与 {@link #BAD_DEBT_NOT_PROVISIONED}（按期末账龄重算目标）
     * 同一思路。留抵月份（应纳 ≤ 0）直接 PASS，不问。
     */
    String SURCHARGE_NOT_PROVISIONED = "SURCHARGE_NOT_PROVISIONED";

    /**
     * 本期有应纳或留抵增值税、但没做月末结转（M149）：2221-01 进项与 2221-02 销项是<b>年度累计</b>口径，
     * 月末不轧差转入 2221-06 未交增值税，资产负债表「应交税费」会一直显示累计销项减进项，
     * 次月缴税时账上也没有科目能承接这笔支付。
     *
     * <p>判据是「<b>结转金额对不对</b>」而不是「有没有单」：结转之后又补记了销项（新增出库/退货），
     * 底稿的应纳变了，结转单里记的还是旧数，同样要重转——与本接口的
     * {@link #SURCHARGE_NOT_PROVISIONED}、{@link #BAD_DEBT_NOT_PROVISIONED} 同一思路。
     */
    String VAT_NOT_TRANSFERRED = "VAT_NOT_TRANSFERRED";

    /**
     * 季末月：本年累计应纳税额还没预缴足（M150）。<b>只在季末月判</b>——企业所得税按季预缴，
     * 1/2/4/5/7/8/10/11 月本来就不该有预缴单，每月都判会让这 8 个月永远挂一条警告，
     * 检查项一旦常态红就等于没有。
     *
     * <p>判据是「<b>应纳额对不对</b>」而不是「有没有单」：已有预缴单但此后利润表又变了
     * （季末补记出库/退货），年累计应纳与单里记的不一致同样要重提——与
     * {@link #VAT_NOT_TRANSFERRED}、{@link #SURCHARGE_NOT_PROVISIONED} 同一思路。
     */
    String INCOME_TAX_NOT_PROVISIONED = "INCOME_TAX_NOT_PROVISIONED";

    /** 系统应有的检查项全集：缺了要显性告诉用户（「全绿」不能是假的） */
    List<String> ALL_CODES = List.of(
            VOUCHER_UNBALANCED,
            VOUCHER_LINE_ANOMALY,
            DRAFT_VOUCHER,
            OPENING_STOCK_MISMATCH,
            UNBOOKED_STOCK,
            UNKNOWN_TRANS_TYPE,
            STOCK_VOUCHER_GAP,
            UNREVIEWED_DOC,
            OVERHEAD_UNALLOCATED,
            IMPAIRMENT_NOT_PROVISIONED,
            PROD_VARIANCE_UNCLOSED,
            PRICE_DIFF_UNALLOCATED,
            BAD_DEBT_NOT_PROVISIONED,
            TAX_SPLIT_INCONSISTENT,
            SURCHARGE_NOT_PROVISIONED,
            VAT_NOT_TRANSFERRED,
            INCOME_TAX_NOT_PROVISIONED);

    /** 严重级：BLOCK 硬拦（必须修好才能关账）/ WARN 可放行（必须填原因） */
    enum Severity {
        BLOCK, WARN
    }

    /** 检查项编码，取值见本接口常量 */
    String code();

    /** 中文名（列表展示） */
    String name();

    /** 归属模块（purchase / sales / inventory / finance / report） */
    String module();

    Severity severity();

    /** 展示排序，小的在前 */
    default int order() {
        return 100;
    }

    /**
     * 执行检查。
     *
     * @param period 期间 {@code yyyy-MM}
     * @param from   期间首日（含）
     * @param to     下月首日（<b>不含</b>）——右端点用开区间，避免漏掉月末当天的时分秒（设计 D6）
     */
    PeriodCloseCheckResult check(String period, LocalDate from, LocalDate to);
}
