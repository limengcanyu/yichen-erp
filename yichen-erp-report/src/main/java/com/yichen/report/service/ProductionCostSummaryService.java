package com.yichen.report.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.report.dto.ProductionCostAccountView;
import com.yichen.report.dto.ProductionCostAnomalyView;
import com.yichen.report.dto.ProductionCostFlowView;
import com.yichen.report.dto.ProductionCostRevalPairRow;
import com.yichen.report.dto.ProductionCostRevaluationBreakdownView;
import com.yichen.report.dto.ProductionCostSummaryView;
import com.yichen.report.dto.ProductionCostWipDiffBreakdownView;
import com.yichen.report.mapper.ProductionCostSummaryMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 生产成本月结与在制品对账（M76，见 {@code docs/production-cost-summary-design.md}）。
 *
 * <p><b>纯查询</b>：不新增表、不写任何东西、不改任何既有取数。流水从 {@code inv_transaction} /
 * {@code inv_overhead_*} 取，成本科目余额自己查凭证行并排除期末结转凭证（成本科目没有期末结转，
 * 历史上被结转过一次，见 mapper 的注释），报表永远等于流水之和（坑 62 / 坑 78：能查就别存第二份）。
 *
 * <p>口径要点：
 * <ul>
 *   <li>完工与退料靠 {@code source_biz_no} 区分（M59-A D3），退料冲减材料投入；</li>
 *   <li>期末在制给两个数：总账口径（权威）与流水口径（{@code M − R + O − V}，D16），差额就是账实不符；</li>
 *   <li>差额必须归因（D8），只给数字用户没法处理；</li>
 *   <li><b>入口规则不进服务层</b>（坑 70）：期间合法性在这里校验，但「未来期间」不报错，
 *       只把 {@code partial} 置真让页面提示。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ProductionCostSummaryService {

    /** 金额比较阈值：按界面显示精度取 0.01（坑 42） */
    private static final BigDecimal EPS = new BigDecimal("0.01");

    /** M126 重估配平容差：5 厘（凭证取整到分、流水按单价×数量算，必有厘级尾差） */
    private static final BigDecimal PAIR_TOLERANCE = new BigDecimal("0.005");

    /** M126 一分钟内同侧 ≥20 笔未配对 → 判为一次性灌库数据 */
    private static final int BULK_MIN = 20;

    /** M126 未配对明细最多返回笔数 */
    private static final int UNPAIRED_LIMIT = 50;

    private static final String ANOMALY_WIP_NEGATIVE = "WIP_NEGATIVE";
    private static final String ANOMALY_WIP_MISMATCH = "WIP_MISMATCH";
    private static final String ANOMALY_RECEIPT_UNSPLIT = "RECEIPT_UNSPLIT";
    private static final String ANOMALY_OVERHEAD_NOT_COLLECTED = "OVERHEAD_NOT_COLLECTED";
    private static final String ANOMALY_ALLOC_NE_COLLECT = "ALLOC_NE_COLLECT";
    private static final String ANOMALY_VARIANCE_UNSETTLED = "VARIANCE_UNSETTLED";

    private static final String PRODUCTION = "5001";
    private static final String PRODUCTION_VARIANCE = "5002";
    private static final String OVERHEAD = "5101";
    private static final String FALLBACK_NAME_PRODUCTION = "生产成本";
    private static final String FALLBACK_NAME_VARIANCE = "生产成本差异";
    private static final String FALLBACK_NAME_OVERHEAD = "制造费用";

    private final ProductionCostSummaryMapper mapper;

    public ProductionCostSummaryView summary(String period) {
        YearMonth month = parsePeriod(period);
        String normalized = month.toString();
        LocalDate fromDate = month.atDay(1);
        LocalDate toDate = month.atEndOfMonth();
        LocalDateTime from = fromDate.atStartOfDay();
        LocalDateTime to = month.plusMonths(1).atDay(1).atStartOfDay();

        ProductionCostSummaryView view = new ProductionCostSummaryView();
        view.setPeriod(normalized);
        view.setFrom(fromDate);
        view.setTo(toDate);
        view.setPartial(toDate.isAfter(LocalDate.now()));

        ProductionCostFlowView periodFlow = buildFlow(mapper.selectFlow(from, to),
                mapper.selectReceiptRevaluation(from, to),
                mapper.selectCollected(normalized, normalized),
                mapper.selectAllocated(normalized, normalized));
        ProductionCostFlowView ytdFlow = buildFlow(mapper.selectFlowBefore(to),
                mapper.selectReceiptRevaluationBefore(to),
                mapper.selectCollected("0000-00", normalized),
                mapper.selectAllocated("0000-00", normalized));
        view.setPeriodFlow(periodFlow);
        view.setYtdFlow(ytdFlow);

        BigDecimal balance5001 = balanceOf(PRODUCTION, toDate);
        BigDecimal balance5002 = balanceOf(PRODUCTION_VARIANCE, toDate);
        BigDecimal balance5101 = balanceOf(OVERHEAD, toDate);

        // D16：流水口径在制 = 材料 − 完工 + 归集 − 重估（分配 A 在 5002 与 5101 里互抵）
        BigDecimal wipFlow = scale(ytdFlow.getMaterialAmount()
                .subtract(ytdFlow.getReceiptAmount())
                .add(ytdFlow.getCollectedAmount())
                .subtract(ytdFlow.getRevaluationAmount()));
        BigDecimal wipGl = scale(balance5001.add(balance5002).add(balance5101));
        view.setWipFlow(wipFlow);
        view.setWipGl(wipGl);
        view.setWipDiff(scale(wipGl.subtract(wipFlow)));

        List<ProductionCostAccountView> accounts = new ArrayList<>(3);
        // M126 D1：「完工凭证到底拆没拆」只有凭证知道，所以两行的「应记」按凭证已拆的金额算，
        // 而不是按流水「该拆多少」算。差别就是拆行镜像——流水带分项但凭证整额贷 5001 时，
        // 按流水算会让 5001 少记一段贷方、5002 多记一段贷方，两行 diff 各自虚高同一笔（真机 821.7128）。
        BigDecimal varianceCredited = scale(nvl(mapper.selectReceiptVarianceCredited(toDate)));
        BigDecimal receiptFeeSegment = scale(nvl(mapper.selectReceiptFeeSegment(to)));
        BigDecimal splitMirror = scale(receiptFeeSegment.subtract(varianceCredited));
        // M126：5001 上「重估对方科目写死 5001」的那一截（M86 前存量）。先算好，归因文案和分层共用，
        // 免得两处各查一次、还容易查成两个不同口径。
        ProductionCostSummaryMapper.DebitCreditRow legacyRow =
                mapper.selectCostAdjustDebitCredit(PRODUCTION, toDate);
        BigDecimal subjectLegacyAmount = scale(nvl(legacyRow == null ? null : legacyRow.getDebit())
                .subtract(nvl(legacyRow == null ? null : legacyRow.getCredit())));
        // M86 D8：5001 只承担材料（材料投入 − 完工贷记 5001）、5002 承担工费（分配 − 重估 − 完工贷记 5002）。
        // 完工贷记两段之和 = 完工总额，所以存货侧一分不动，只是决定两行的「应记」怎么分。
        accounts.add(account(PRODUCTION, nameOf(PRODUCTION, FALLBACK_NAME_PRODUCTION),
                scale(ytdFlow.getMaterialAmount().subtract(ytdFlow.getReceiptAmount()).add(varianceCredited)),
                balance5001, toDate, causeFor5001(ytdFlow, subjectLegacyAmount), splitMirror));
        accounts.add(account(PRODUCTION_VARIANCE, nameOf(PRODUCTION_VARIANCE, FALLBACK_NAME_VARIANCE),
                scale(ytdFlow.getAllocatedAmount()
                        .subtract(ytdFlow.getRevaluationAmount())
                        .subtract(varianceCredited)),
                balance5002, toDate, causeFor5002(ytdFlow), splitMirror));
        accounts.add(account(OVERHEAD, nameOf(OVERHEAD, FALLBACK_NAME_OVERHEAD),
                scale(ytdFlow.getCollectedAmount().subtract(ytdFlow.getAllocatedAmount())),
                balance5101, toDate, "本期归集与分配不等：要么还没分配，要么分配金额取自别的归集单",
                BigDecimal.ZERO));
        view.setAccounts(accounts);

        // M126：把 wipDiff 拆成能指到笔数的三份（重估凭证差 / 5001 上的旧口径 / 拆行镜像），
        // residual 必须为 0——不为 0 是分层漏了一类，测试要红（设计 §4 D3）
        view.setWipDiffBreakdown(buildWipDiffBreakdown(view, toDate, splitMirror, subjectLegacyAmount));
        view.setRevaluationBreakdown(buildRevaluationBreakdown(to, toDate, ytdFlow));

        view.setAnomalies(buildAnomalies(view, periodFlow, balance5002));
        return view;
    }

    // ------------------------------------------------------------ 组装

    private ProductionCostFlowView buildFlow(List<ProductionCostSummaryMapper.FlowRow> rows,
                                             ProductionCostSummaryMapper.SumRow reval,
                                             ProductionCostSummaryMapper.SumRow collected,
                                             ProductionCostSummaryMapper.SumRow allocated) {
        ProductionCostFlowView flow = new ProductionCostFlowView();
        BigDecimal material = BigDecimal.ZERO;
        BigDecimal materialQty = BigDecimal.ZERO;
        BigDecimal materialReturn = BigDecimal.ZERO;
        BigDecimal materialReturnQty = BigDecimal.ZERO;
        for (ProductionCostSummaryMapper.FlowRow row : rows) {
            if (row.getKind() == null) {
                continue;
            }
            switch (row.getKind()) {
                case "material" -> {
                    material = material.add(nvl(row.getAmount()));
                    materialQty = materialQty.add(nvl(row.getQty()));
                    flow.setMaterialCount(flow.getMaterialCount() + row.getTxCount());
                }
                case "material_return" -> {
                    materialReturn = materialReturn.add(nvl(row.getAmount()));
                    materialReturnQty = materialReturnQty.add(nvl(row.getQty()));
                    flow.setMaterialReturnCount(flow.getMaterialReturnCount() + row.getTxCount());
                }
                case "receipt" -> {
                    flow.setReceiptAmount(scale(nvl(row.getAmount())));
                    flow.setReceiptQty(scale(nvl(row.getQty())));
                    flow.setReceiptCount(row.getTxCount());
                    flow.setReceiptUnsplitCount(row.getUnsplitCount());
                    // M86：完工按「材料 / 工费」两段看，与 poster 的拆行规则同构
                    BigDecimal receiptMaterial = scale(nvl(row.getMaterialAmount()));
                    flow.setReceiptMaterialAmount(receiptMaterial);
                    flow.setReceiptFeeAmount(scale(flow.getReceiptAmount().subtract(receiptMaterial)));
                    flow.setReceiptSplitAmount(scale(nvl(row.getSplitAmount())));
                }
                default -> {
                }
            }
        }
        // 退料单列给用户看，同时从材料投入里扣掉（退料是「材料回来了」，不是完工）
        flow.setMaterialReturnAmount(scale(materialReturn));
        flow.setMaterialReturnQty(scale(materialReturnQty));
        flow.setMaterialAmount(scale(material.subtract(materialReturn)));
        flow.setMaterialQty(scale(materialQty.subtract(materialReturnQty)));

        flow.setCollectedAmount(scale(nvl(collected.getAmount())));
        flow.setCollectedCount(collected.getCnt());
        flow.setAllocatedAmount(scale(nvl(allocated.getAmount())));
        flow.setAllocatedCount(allocated.getCnt());
        flow.setRevaluationAmount(scale(nvl(reval.getAmount())));
        flow.setRevaluationCount(reval.getCnt());
        return flow;
    }

    // ------------------------------------------------------------ M126：在制差异分层

    /**
     * 把 {@code wipDiff} 拆成「重估凭证差 / 5001 旧口径 / 拆行镜像」三份（设计 §4 D1–D3）。
     *
     * <p>公式：{@code explained = subjectLegacyAmount − revaluationVoucherGap}。
     * 符号的来历（真机 2026-12 复算）：重估凭证在 5002 上多记贷方 → 5002 实记更负 → {@code wipGl} 更小 →
     * 对 {@code wipDiff} 的贡献是负；记到 5001 的借方则让 {@code wipGl} 更大 → 贡献为正。
     * 拆行镜像在 5001 / 5002 上正负互抵，<b>不进入 explained</b>。
     */
    private ProductionCostWipDiffBreakdownView buildWipDiffBreakdown(ProductionCostSummaryView view,
                                                                      LocalDate toDate,
                                                                      BigDecimal splitMirror,
                                                                      BigDecimal subjectLegacyAmount) {
        ProductionCostSummaryMapper.DebitCreditRow variance =
                mapper.selectCostAdjustDebitCredit(PRODUCTION_VARIANCE, toDate);
        // 5002 是借增科目、重估记贷方，所以「贷 − 借」就是凭证替流水记下的那一截
        BigDecimal voucherNet = scale(nvl(variance == null ? null : variance.getCredit())
                .subtract(nvl(variance == null ? null : variance.getDebit())));
        BigDecimal flowReval = scale(nvl(view.getYtdFlow().getRevaluationAmount()));

        ProductionCostWipDiffBreakdownView breakdown = new ProductionCostWipDiffBreakdownView();
        breakdown.setRevaluationVoucherGap(scale(voucherNet.subtract(flowReval)));
        breakdown.setSubjectLegacyAmount(scale(subjectLegacyAmount));
        breakdown.setReceiptSplitMirror(scale(splitMirror));
        breakdown.setExplained(scale(breakdown.getSubjectLegacyAmount()
                .subtract(breakdown.getRevaluationVoucherGap())));
        breakdown.setResidual(scale(scale(view.getWipDiff()).subtract(breakdown.getExplained())));
        return breakdown;
    }

    /**
     * 重估三副本里「流水 vs 凭证」的双向未配对清单（设计 §4 D2）。
     *
     * <p>为什么不比三个总量：调整单把在库差额记 {@code diff_amount}、已实现差额记 {@code realized_diff_amount}，
     * 流水只写一条金额载体，三个总量天然不同（真机 {@code 5526.4737 / 7233.7483 / 6278.6106}）。
     * 而「同一笔重估在流水和凭证上是不是同一个金额」是可以逐笔问的——这才是能处理的差。
     *
     * <p>配平用贪心：金额同号且相差 ≤ {@link #PAIR_TOLERANCE} 视为同一笔。真机 335 笔流水配掉 259 对，
     * 剩 76 笔流水 / 68 张凭证，净值正好等于 {@code voucherFlowGap}。
     */
    private ProductionCostRevaluationBreakdownView buildRevaluationBreakdown(LocalDateTime to, LocalDate toDate,
                                                                             ProductionCostFlowView ytd) {
        ProductionCostRevaluationBreakdownView view = new ProductionCostRevaluationBreakdownView();
        List<ProductionCostSummaryMapper.RevalRow> flows = mapper.selectRevalFlowRows(to);
        List<ProductionCostSummaryMapper.RevalRow> vouchers = mapper.selectRevalVoucherRows(toDate);

        view.setFlowAmount(scale(nvl(ytd.getRevaluationAmount())));
        view.setFlowCount(ytd.getRevaluationCount());
        BigDecimal voucherAmount = BigDecimal.ZERO;
        for (ProductionCostSummaryMapper.RevalRow v : vouchers) {
            voucherAmount = voucherAmount.add(nvl(v.getAmount()));
        }
        view.setVoucherAmount(scale(voucherAmount));
        view.setVoucherCount(vouchers.size());
        view.setVoucherFlowGap(scale(view.getVoucherAmount().subtract(view.getFlowAmount())));

        ProductionCostSummaryMapper.DebitCreditRow production =
                mapper.selectCostAdjustDebitCredit(PRODUCTION, toDate);
        view.setSubjectLegacyAmount(scale(nvl(production == null ? null : production.getDebit())
                .subtract(nvl(production == null ? null : production.getCredit()))));

        boolean[] used = new boolean[vouchers.size()];
        List<ProductionCostSummaryMapper.RevalRow> unpairedFlows = new ArrayList<>();
        for (ProductionCostSummaryMapper.RevalRow flow : flows) {
            BigDecimal amount = nvl(flow.getAmount());
            int hit = -1;
            for (int i = 0; i < vouchers.size(); i++) {
                if (used[i]) {
                    continue;
                }
                BigDecimal candidate = nvl(vouchers.get(i).getAmount());
                if (amount.signum() != candidate.signum()) {
                    continue;
                }
                if (amount.subtract(candidate).abs().compareTo(PAIR_TOLERANCE) <= 0) {
                    hit = i;
                    break;
                }
            }
            if (hit >= 0) {
                used[hit] = true;
            } else {
                unpairedFlows.add(flow);
            }
        }
        List<ProductionCostSummaryMapper.RevalRow> unpairedVouchers = new ArrayList<>();
        for (int i = 0; i < vouchers.size(); i++) {
            if (!used[i]) {
                unpairedVouchers.add(vouchers.get(i));
            }
        }

        // 「灌库批次」按分钟分桶现算，不写死日期：换库/换月后仍然有效（设计 §4 D2）
        java.util.Map<LocalDateTime, Integer> flowBuckets = minuteBuckets(unpairedFlows);
        java.util.Map<LocalDateTime, Integer> voucherBuckets = minuteBuckets(unpairedVouchers);

        view.setUnpairedFlowCount(unpairedFlows.size());
        view.setUnpairedFlowAmount(scale(sumOf(unpairedFlows)));
        view.setUnpairedVoucherCount(unpairedVouchers.size());
        view.setUnpairedVoucherAmount(scale(sumOf(unpairedVouchers)));
        view.setUnpairedFlow(toPairRows(unpairedFlows, flowBuckets));
        view.setUnpairedVoucher(toPairRows(unpairedVouchers, voucherBuckets));
        view.setBulkFlowCount(unpairedFlows.stream()
                .filter(r -> isBulk(r, flowBuckets)).count());
        view.setBulkVoucherCount(unpairedVouchers.stream()
                .filter(r -> isBulk(r, voucherBuckets)).count());
        return view;
    }

    /** 未配对明细按「分钟」分桶，用来识别一次性灌库的批次 */
    private static java.util.Map<LocalDateTime, Integer> minuteBuckets(
            List<ProductionCostSummaryMapper.RevalRow> rows) {
        java.util.Map<LocalDateTime, Integer> buckets = new java.util.HashMap<>();
        for (ProductionCostSummaryMapper.RevalRow row : rows) {
            LocalDateTime minute = row.getMoment() == null
                    ? LocalDateTime.MIN : row.getMoment().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
            buckets.merge(minute, 1, Integer::sum);
        }
        return buckets;
    }

    private static boolean isBulk(ProductionCostSummaryMapper.RevalRow row,
                                  java.util.Map<LocalDateTime, Integer> buckets) {
        LocalDateTime minute = row.getMoment() == null
                ? LocalDateTime.MIN : row.getMoment().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        return buckets.getOrDefault(minute, 0) >= BULK_MIN;
    }

    private static BigDecimal sumOf(List<ProductionCostSummaryMapper.RevalRow> rows) {
        BigDecimal sum = BigDecimal.ZERO;
        for (ProductionCostSummaryMapper.RevalRow row : rows) {
            sum = sum.add(nvl(row.getAmount()));
        }
        return sum;
    }

    /** 未配对明细：按金额绝对值降序取前 {@link #UNPAIRED_LIMIT} 笔（金额大的更可能是真错账） */
    private static List<ProductionCostRevalPairRow> toPairRows(
            List<ProductionCostSummaryMapper.RevalRow> rows,
            java.util.Map<LocalDateTime, Integer> buckets) {
        List<ProductionCostSummaryMapper.RevalRow> sorted = new ArrayList<>(rows);
        sorted.sort((a, b) -> nvl(b.getAmount()).abs().compareTo(nvl(a.getAmount()).abs()));
        List<ProductionCostRevalPairRow> result = new ArrayList<>();
        for (ProductionCostSummaryMapper.RevalRow row : sorted) {
            if (result.size() >= UNPAIRED_LIMIT) {
                break;
            }
            ProductionCostRevalPairRow item = new ProductionCostRevalPairRow();
            item.setBizNo(row.getBizNo());
            item.setAmount(scale(nvl(row.getAmount())));
            item.setBizDate(row.getMoment() == null ? null : row.getMoment().toLocalDate());
            item.setBulk(isBulk(row, buckets));
            result.add(item);
        }
        return result;
    }

    private List<ProductionCostAnomalyView> buildAnomalies(ProductionCostSummaryView view,
                                                           ProductionCostFlowView periodFlow,
                                                           BigDecimal balance5002) {
        List<ProductionCostAnomalyView> list = new ArrayList<>();
        if (view.getWipGl().compareTo(BigDecimal.ZERO) < 0) {
            list.add(new ProductionCostAnomalyView(ANOMALY_WIP_NEGATIVE, "WARN",
                    "期末在制为负（" + money(view.getWipGl()) + "）：完工转出大于材料投入与工费归集之和。"
                            + "M86 之后新的完工已按材料/工费拆行，若仍为负，多半是历史完工积下的贷方余额"
                            + "（无材料分项的完工只能整额贷记 5001），可用本品类下方的「成本口径订正」搬到 5002",
                    view.getWipGl()));
        }
        if (view.getWipDiff().abs().compareTo(EPS) >= 0) {
            list.add(new ProductionCostAnomalyView(ANOMALY_WIP_MISMATCH, "WARN",
                    "总账在制与流水在制差 " + money(view.getWipDiff())
                            + "：明细见下方三科目对账的「归因」列",
                    view.getWipDiff()));
        }
        if (periodFlow.getReceiptUnsplitCount() > 0) {
            BigDecimal unsplitAmount = scale(periodFlow.getReceiptAmount()
                    .subtract(periodFlow.getReceiptSplitAmount()));
            list.add(new ProductionCostAnomalyView(ANOMALY_RECEIPT_UNSPLIT, "INFO",
                    "本期 " + periodFlow.getReceiptCount() + " 笔完工入库里有 "
                            + periodFlow.getReceiptUnsplitCount() + " 笔没带**材料**分项，"
                            + "涉及金额 " + money(unsplitAmount)
                            + "：这些完工只能整额贷记 5001，不拆材料/工费"
                            + "（M91 起重估会把分项回填到入库流水，此后新完工不再出现；"
                            + "仍有的属 M91 之前的历史数据，或完工后从未重估过）",
                    // M86：这一项原先 amount 恒为 null（只报笔数）。现在能算出「缺分项那部分金额」，
                    // 页面既能看笔数也能看金额；口径与 D8 的「材料部分」重算逐字同构
                    unsplitAmount));
        }
        if (periodFlow.getCollectedAmount().signum() == 0 && periodFlow.getReceiptCount() > 0) {
            list.add(new ProductionCostAnomalyView(ANOMALY_OVERHEAD_NOT_COLLECTED, "INFO",
                    "本期有 " + periodFlow.getReceiptCount() + " 笔完工入库但没有制造费用归集单，"
                            + "车间的折旧/水电/管理工资没有进入产品成本",
                    BigDecimal.ZERO));
        }
        if (periodFlow.getAllocatedAmount().subtract(periodFlow.getCollectedAmount()).abs()
                .compareTo(EPS) >= 0) {
            list.add(new ProductionCostAnomalyView(ANOMALY_ALLOC_NE_COLLECT, "WARN",
                    "本期制造费用分配 " + money(periodFlow.getAllocatedAmount())
                            + " 与归集 " + money(periodFlow.getCollectedAmount()) + " 不等，差额 "
                            + money(periodFlow.getAllocatedAmount().subtract(periodFlow.getCollectedAmount()))
                            + " 会留在 5101",
                    periodFlow.getAllocatedAmount().subtract(periodFlow.getCollectedAmount())));
        }
        if (balance5002.abs().compareTo(EPS) >= 0) {
            BigDecimal closed = scale(mapper.selectClosedAmount(period(view.getTo())));
            String message;
            if (closed.signum() != 0) {
                // 结转是「逐批重估」，每批各自四舍五入到 4 位，几十批累加会留厘级尾差（真机 0.008）
                message = "5002 期末还余 " + money(balance5002) + "，本期已结转 " + money(closed)
                        + "：这笔余额是逐批四舍五入的尾差，0.01 以内可忽略；"
                        + "若超过 0.01，说明结转之后又发生了新的完工入库或重估，可再结一次";
            } else {
                message = "5002 生产成本差异期末余额 " + money(balance5002)
                        + "：可点页面下方「差异结转」把差异按各批当前成本摊回完工入库批次"
                        + "（在库部分进存货、已销部分进销售成本，差异为贷方时是「冲减」进货成本）";
            }
            list.add(new ProductionCostAnomalyView(ANOMALY_VARIANCE_UNSETTLED, "INFO", message, balance5002));
        }
        return list;
    }

    private ProductionCostAccountView account(String code, String name, BigDecimal should,
                                              BigDecimal actual, LocalDate toDate, String causeWhenDiff,
                                              BigDecimal splitMirror) {
        ProductionCostAccountView row = new ProductionCostAccountView();
        row.setSubjectCode(code);
        row.setSubjectName(name);
        row.setShouldAmount(should);
        row.setSplitMirror(scale(splitMirror));
        row.setActualAmount(scale(actual));
        // M86 D8：订正只动凭证侧、不动流水侧，所以「应记」不会跟着变。
        // 把已订正净额从差额里扣掉，订正前后 diff 逐分不变（否则一订正就报红，把「修账」变成「报错」）
        BigDecimal adjust = scale(mapper.selectAdjustAmount(code, toDate));
        row.setAdjustAmount(adjust);
        // M87 D17：结转金额**只做展示列、不参与 diff**。结转是「逐批重估」，它会写一条 COST_ADJ 流水，
        // 而 should 侧（revaluationAmount）本来就按流水算 —— should 因此自动跟着变，
        // 再从这里扣一次等于扣两遍（实现阶段实测：扣了以后 diff 从 −100 变成 −200）。
        row.setClosedAmount(PRODUCTION_VARIANCE.equals(code)
                ? scale(mapper.selectClosedAmount(period(toDate))) : BigDecimal.ZERO);
        BigDecimal diff = scale(actual.subtract(should).subtract(adjust));
        row.setDiff(diff);
        String cause = diff.abs().compareTo(EPS) >= 0 ? causeWhenDiff : null;
        if (cause != null && PRODUCTION_VARIANCE.equals(code) && row.getClosedAmount().signum() != 0) {
            // 结转写过 COST_ADJ 流水 → should 侧的 revaluationAmount 跟着涨，但「部分出库批次」的
            // 已销差额只进凭证、不进库存流水（adjustOne 只调在手那部分），于是 should 涨得比 closed 少一截。
            // 这个缺口是 M76 定下的重估口径的固有差，不是结转漏账 —— 写清楚，别让用户以为是新问题。
            cause = "本期已结转 " + money(row.getClosedAmount()) + "，实记已摊平；"
                    + "剩余差额属重估流水口径：部分出库批次的已销差额只进凭证、不进库存流水，"
                    + "「应记」因此少算这部分。原始归因：" + causeWhenDiff;
        }
        row.setCause(cause);
        ProductionCostSummaryMapper.DebitCreditRow dc = mapper.selectDebitCredit(code, toDate);
        if (dc != null) {
            row.setVoucherDebit(scale(nvl(dc.getDebit())));
            row.setVoucherCredit(scale(nvl(dc.getCredit())));
        }
        return row;
    }

    /**
     * 5001 的差额归因：有重估流水就指向「重估改写流水」，否则是期初/手工凭证。
     *
     * <p>真机就是前一类：66 笔 {@code COST_ADJ} 改写了领料与完工流水的 {@code cost_amount}，
     * 而凭证在重估之前已经按旧金额记过账 —— 流水变了、账没变。
     */
    /**
     * 5001 的归因。M126 起 5001 的差额会被分层还原成「重估对方科目记到 5001」这一块（真机只剩 7.40），
     * 文案必须点名它，否则用户按旧文案去查「无分项完工」会查不到任何东西。
     */
    private String causeFor5001(ProductionCostFlowView ytd, BigDecimal subjectLegacyAmount) {
        if (subjectLegacyAmount.signum() != 0) {
            return "本期差额来自「重估对方科目记到 5001」的旧口径凭证 " + money(subjectLegacyAmount)
                    + "（M86 之前重估的对方科目写死 5001），明细见下方「在制差异归因」；"
                    + "完工缺分项的镜像已单列，不再体现为 5001 的差额";
        }
        if (ytd.getReceiptCount() > 0) {
            return "有直接记进 5001 的凭证没有对应的领料/完工流水（如领料成本重估、手工调整凭证），"
                    + "或有完工流水被重估改写而凭证仍按旧值记账；"
                    + "若 5001 是贷方余额，还可能是无材料分项的历史完工（可用「成本口径订正」搬到 5002）";
        }
        return "期初余额或手工凭证：5 开头科目一般不应有期初，检查是否有手工记进 5001 的凭证";
    }

    /**
     * 5002 的归因：分配进借方、完工重估进贷方，两边不等就是差额。
     *
     * <p>真机（2026-12）的形状：重估流水 66 笔合计 7,097.85，而凭证贷 5002 是 7,999.99 —— 差
     * 902.14 不是口径错，是「重估流水与凭证不同步」。归因要能把这句话说出来，用户才知道去查什么。
     */
    private String causeFor5002(ProductionCostFlowView ytd) {
        if (ytd.getAllocatedCount() > 0 && ytd.getRevaluationCount() == 0) {
            return "已分配制造费用但没有任何完工成本重估：费用停在 5002，没有摊进完工成本（1405）";
        }
        return "重估流水合计 " + money(ytd.getRevaluationAmount()) + "（" + ytd.getRevaluationCount()
                + " 笔）与凭证贷 5002 的金额不同步：有重估没生成凭证、或凭证金额与流水不一致，"
                + "差额留在 5002";
    }

    // ------------------------------------------------------------ 工具

    /** 成本科目实记余额：自己查凭证行并排除期末结转（理由见 mapper 注释） */
    private BigDecimal balanceOf(String code, LocalDate toDate) {
        BigDecimal value = mapper.selectCostBalance(code, toDate);
        return scale(value == null ? BigDecimal.ZERO : value);
    }

    private String nameOf(String code, String fallback) {
        String name = mapper.selectSubjectName(code);
        return name == null || name.isBlank() ? fallback : name;
    }

    /** 期间不合法抛 10001；未来期间不报错（D11，纯查询） */
    private YearMonth parsePeriod(String period) {
        if (period == null || period.isBlank()) {
            return YearMonth.now();
        }
        try {
            return YearMonth.parse(period.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM，例如 2026-12");
        }
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 截止日所属期间（yyyy-MM）：结转单按期间记，与对账截止日的「期末」对齐 */
    private static String period(java.time.LocalDate toDate) {
        return java.time.YearMonth.from(toDate).toString();
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(4, RoundingMode.HALF_UP);
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
