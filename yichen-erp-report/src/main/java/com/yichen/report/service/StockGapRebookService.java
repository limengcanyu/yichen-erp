package com.yichen.report.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.report.dto.StockGapRebookRequest;
import com.yichen.report.dto.StockGapRebookResult;
import com.yichen.report.dto.VoucherGapResponse;
import com.yichen.report.dto.VoucherGapRow;
import com.yichen.report.mapper.GapDocAmountMapper;
import com.yichen.report.support.TransTypeScope;
import com.yichen.report.support.VoucherBizFamily;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 存货缺口单据重记账（M131 起；模板按流水类型拆凭证见 M132 {@code docs/stock-gap-rebook-template-design.md}）。
 *
 * <p>处置对象是 M57 缺口台账里那两类「凭证载体缺了」的单：
 * <ul>
 *   <li>{@code VOIDED}：单据与库存都在、凭证被作废了 → <b>照抄原 VOID 凭证的分录</b>重出一张。
 *       照抄而不是按族重算，是因为原凭证本来就是对的（真机 7 张 73.50 = 7 × 10.5 一分不差），
 *       重算等于让两套口径去打同一笔账（坑 224）。</li>
 *   <li>{@code MISSING}：库存动过、凭证一条都没有 → 按「族 + 流水类型」模板重出。
 *       生产族<b>一个工单出两张</b>（领料 {@code PROD_ISSUE} + 完工 {@code PROD_RECEIPT}），
 *       盘点族按净额一张（方向由净额符号定）；未登记的组合一律拒绝修（不猜科目，猜错了是第二笔错账）。</li>
 * </ul>
 *
 * <p><b>不动的三样东西</b>：原 VOID 凭证（保留作废这个审计事实）、库存流水、单据状态。
 * 不「复活」原凭证、不回滚库存——真机上这 10 张的货确实在库，错的是总账少了这一笔。</p>
 *
 * <p>重记账凭证的 {@code biz_no} 是 {@code 原单号 + "-REBOOK"}，幂等按 {@code (biz_type, biz_id)} 判
 * （M132 起一张单可能有两张凭证，靠 biz_type 区分；biz_no 列只有 32 字符，拼不下类型名）。
 * 新凭证<b>用原单据的 {@code biz_id}</b>。难点在 {@code uk_fin_voucher_biz} 是
 * {@code (tenant_id, biz_type, biz_id)} 且<b>不过滤 status</b>：原 VOID 凭证仍占着坑，
 * 直接用原 id 重出会被唯一索引挡掉（这就是真机那 7 张长期「只能看不能修」的原因）。</p>
 *
 * <p>解决办法是<b>腾坑</b>而不是换 id 绕开：先把原 VOID 凭证的 {@code biz_id} 挪到负数段、
 * {@code biz_no} 加 {@code -VOID} 后缀（墓碑），唯一索引的坑就空出来了，新凭证用原 {@code biz_id} 落到
 * 该单据名下——<b>台账按 {@code (族, biz_id)} 对账，只有这样重记账后的凭证才会被算进原单据</b>。
 * 第一版用「新凭证取负 id」绕开，台账立刻多出「作废 −120 + 无库存流水 +120」一对假缺口
 * （合计虽为 0，单据级看着仍不平），这是必须腾坑的实证。墓碑凭证由凭证侧聚合跳过（{@code biz_id < 0}）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockGapRebookService {

    /** 新凭证单号的固定段；完整幂等键见 {@link #rebookBizNo} */
    public static final String REBOOK_SUFFIX = "-REBOOK";

    /** {@code fin_voucher.biz_no} 的列宽（迁移 V11），重记账拼出来的单号不能超 */
    private static final int BIZ_NO_MAX = 32;

    /** 被腾坑的原作废凭证的单号后缀（它的 biz_id 被挪到负数段，标记「已作废、不参与对账」） */
    public static final String VOID_SUFFIX = "-VOID";

    public static final String RESULT_CREATED = "CREATED";
    public static final String RESULT_SKIPPED = "SKIPPED";
    public static final String RESULT_SKIPPED_ZERO = "SKIPPED_ZERO";
    public static final String RESULT_FAILED = "FAILED";

    /**
     * 分录方向怎么定。
     *
     * <p>{@code FIXED}：按模板写死的借贷（入库族的借方是存货、出库族的贷方是存货）；
     * {@code NET_BY_SIGN}：按该单净额符号定，正 → 借 debit 贷 credit，负 → 翻转（盘点/修正）。</p>
     *
     * <p>{@code FIXED} 的模板已经把业务方向写死（{@code PURCHASE_RETURN} 的 {@code 借2202/贷1405} 本身就是出库），
     * 所以它<b>不按净额符号翻转</b>——出库类流水净额天然为负，再翻一次就成了「借 1405 贷 2202」（方向翻两次）。
     * 翻转只属于 {@code NET_BY_SIGN}：盘点/修正靠净额符号区分盘盈与盘亏（AGENTS 坑 44 的同一原则）。</p>
     */
    public enum Mode { FIXED, NET_BY_SIGN }

    /**
     * 一个模板项：一组流水类型 → 一张凭证的科目摆法。
     *
     * <p>{@code transTypes} 是「任一命中」语义：{@code INV_CHECK} 的盘点单可能只有 {@code CHECK_IN}
     * 或只有 {@code CHECK_OUT}，两者都该命中同一条模板。未登记的流水类型会整体拒绝（见 {@link #matchTemplates}）。</p>
     */
    public record VoucherTemplate(Set<String> transTypes, String voucherBizType, Mode mode,
                                  String debitSubject, String creditSubject) {
    }

    /**
     * 模板表：<b>族（{@link VoucherGapRow#getFamily()}，不是 bizType）</b> → 模板项列表。
     *
     * <p>M131 用 {@code bizType} 当键是个真缺陷：台账行的 bizType 取<b>流水侧</b>，生产族拿到的是
     * {@code MES_WORK_ORDER}，而模板登记的是 {@code PROD_RECEIPT} → 永远命中不了、按钮都不给。
     * 族名才是两侧统一的标识（{@link VoucherBizFamily#familyOf}）。</p>
     *
     * <p>只登记「科目摆法唯一确定」的族，科目全部照既有 poster 抄（设计 §4 有出处列），不凭直觉写。
     * 多行族（销售退货四行、委外收货三行）刻意不登记——两行模板补出来的凭证看着平、实际少记一半。</p>
     */
    private static final Map<String, List<VoucherTemplate>> TEMPLATES = new LinkedHashMap<>();

    static {
        TEMPLATES.put("PURCHASE_RECEIVE",
                List.of(fixed("PURCHASE_RECEIVE", "PUR_IN", "1405", "2202")));
        TEMPLATES.put("PURCHASE_RETURN",
                List.of(fixed("PURCHASE_RETURN", "PUR_RET", "2202", "1405")));
        TEMPLATES.put("SALES_DELIVERY",
                List.of(fixed("SALES_DELIVERY", "SALE_OUT", "6401", "1405")));
        // 生产：一个工单出两张（发料与完工各自成账，SAP/用友同口径）
        TEMPLATES.put(VoucherBizFamily.PRODUCTION, List.of(
                fixed("PROD_ISSUE", "MES_OUT", "5001", "1405"),
                fixed("PROD_RECEIPT", "MES_IN", "1405", "5001")));
        TEMPLATES.put("PURCHASE_SUBCONTRACT_ISSUE",
                List.of(fixed("PURCHASE_SUBCONTRACT_ISSUE", "SUBCON_OUT", "1408", "1405")));
        TEMPLATES.put("PURCHASE_SUBCONTRACT_RETURN",
                List.of(fixed("PURCHASE_SUBCONTRACT_RETURN", "SUBCON_RET", "1405", "1408")));
        // 盘点 / 修正：一张单一张凭证，方向由净额符号定（与 StockAdjustVoucherPoster 同口径）
        TEMPLATES.put("INV_CHECK",
                List.of(netBySign("INV_CHECK", Set.of("CHECK_IN", "CHECK_OUT"), "1405", "6602")));
        TEMPLATES.put(VoucherBizFamily.NO_DOC,
                List.of(netBySign("MANUAL_ADJUST", Set.of("OTHER_IN", "OTHER_OUT"), "1405", "6602")));
    }

    /** 分录落在哪一侧 */
    public enum Side { DEBIT, CREDIT }

    /** 金额从单据的哪个字段取（<b>不是</b>按流水重算：流水侧拆不出这几组金额） */
    public enum DocField { COST, AMOUNT, COMPONENT, PROCESSING, TOTAL }

    /** 多行模板的一行：科目 + 金额来源 + 借贷方向 + 摘要后缀 */
    public record DocLine(DocField field, String subject, Side side, String label) {
    }

    /**
     * 多行族模板（M134）：金额全部取自单据侧，因此模板要声明「允许哪些单据状态」与「用哪个字段跟流水净额核对」。
     *
     * <p>{@code transTypes} 与两行模板同语义：该单流水里有模板没覆盖的类型就整体拒绝——补一半比不补更糟。</p>
     */
    public record DocLinesTemplate(Set<String> transTypes, String voucherBizType,
                                   Set<String> allowedStatus, DocField primaryField,
                                   List<DocLine> lines) {
    }

    private static final Map<String, DocLinesTemplate> DOC_TEMPLATES = new LinkedHashMap<>();

    static {
        // 销售退货：成本回冲 + 收入回冲，两组各自平衡（照 SalesReturnService:418-444，不凭直觉写）
        DOC_TEMPLATES.put("SALES_RETURN", new DocLinesTemplate(
                Set.of("SALE_RET"), "SALES_RETURN", Set.of("APPROVED"), DocField.COST,
                List.of(new DocLine(DocField.COST, "1405", Side.DEBIT, "成本回冲"),
                        new DocLine(DocField.COST, "6401", Side.CREDIT, "成本回冲"),
                        new DocLine(DocField.AMOUNT, "6001", Side.DEBIT, "收入冲减"),
                        new DocLine(DocField.AMOUNT, "1122", Side.CREDIT, "收入冲减"))));
        // 委外收货：借 1405 合计 / 贷 1408 组件 / 贷 2202 加工费（照 SubcontractService:651-664）
        DOC_TEMPLATES.put("PURCHASE_SUBCONTRACT_RECEIPT", new DocLinesTemplate(
                Set.of("SUBCON_IN"), "PURCHASE_SUBCONTRACT_RECEIPT", Set.of("POSTED"), DocField.TOTAL,
                List.of(new DocLine(DocField.TOTAL, "1405", Side.DEBIT, "成品入库"),
                        new DocLine(DocField.COMPONENT, "1408", Side.CREDIT, "组件"),
                        new DocLine(DocField.PROCESSING, "2202", Side.CREDIT, "加工费"))));
    }

    /** 登记在册但「不是两行/净额一张」、也不走单据取额的族 → 给人看的原因（不是漏登记，是刻意不登记） */
    private static final Map<String, String> NOT_REGISTERED = Map.of(
            VoucherBizFamily.COST_ADJUST, "成本重估的方向由差额符号定、且与已实现差异成对，请用重估页的补账入口");

    private static final int SCAN_LIMIT = 1000;

    /** 判「金额为 0」的容差：按界面显示精度取 1 分（AGENTS.md 坑 42），与缺口台账的 isZero 同口径 */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private final VoucherGapService voucherGapService;
    private final InvTransactionMapper transactionMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final GapDocAmountMapper gapDocMapper;

    public static VoucherTemplate fixed(String voucherBizType, String transType,
                                        String debitSubject, String creditSubject) {
        return new VoucherTemplate(Set.of(transType), voucherBizType, Mode.FIXED, debitSubject, creditSubject);
    }

    public static VoucherTemplate netBySign(String voucherBizType, Set<String> transTypes,
                                           String debitSubject, String creditSubject) {
        return new VoucherTemplate(transTypes, voucherBizType, Mode.NET_BY_SIGN, debitSubject, creditSubject);
    }

    /**
     * 命中「族 + 该单流水类型集合」的模板项。
     *
     * <p>返回空 = 不可修。两种情况都返回空：族没登记；或该单里有<b>模板没覆盖的流水类型</b>——
     * 后者是关键：只补一半会让单据级仍不平，宁可明说「这一种组合不敢补」。</p>
     */
    public static List<VoucherTemplate> matchTemplates(String family, Collection<String> transTypes) {
        List<VoucherTemplate> all = family == null ? null : TEMPLATES.get(family);
        if (all == null || transTypes == null || transTypes.isEmpty()) {
            return List.of();
        }
        List<VoucherTemplate> hits = new ArrayList<>(all.size());
        Set<String> covered = new LinkedHashSet<>();
        for (VoucherTemplate template : all) {
            if (template.transTypes().stream().anyMatch(transTypes::contains)) {
                hits.add(template);
                covered.addAll(template.transTypes());
            }
        }
        for (String type : transTypes) {
            if (!covered.contains(type)) {
                // 有模板没覆盖的流水类型：补了也只补一半，整体拒绝
                return List.of();
            }
        }
        return hits;
    }

    /** 该（族 + 流水类型集合）有没有登记模板（没有就不给按钮，免得点成失败） */
    public static boolean hasTemplate(String family, Collection<String> transTypes) {
        return !matchTemplates(family, transTypes).isEmpty();
    }

    /**
     * 命中多行族模板（M134）。
     *
     * <p>返回 {@code null} 的两种情形与 {@link #matchTemplates} 同语义：族没登记；或该单流水里有模板没覆盖的类型。
     * 后者尤其重要——多行族的金额虽是整单取，但「这张单还有别的流水类型」意味着台账金额不只这张凭证，
     * 补了只补一半。</p>
     */
    public static DocLinesTemplate matchDocLines(String family, Collection<String> transTypes) {
        DocLinesTemplate template = family == null ? null : DOC_TEMPLATES.get(family);
        if (template == null || transTypes == null || transTypes.isEmpty()) {
            return null;
        }
        for (String type : transTypes) {
            if (!template.transTypes().contains(type)) {
                return null;
            }
        }
        return template;
    }

    /** 族是否登记了多行模板（与「流水类型不覆盖」区分开，文案要给得准） */
    public static boolean hasDocLines(String family) {
        return family != null && DOC_TEMPLATES.containsKey(family);
    }

    /** 两类「凭证载体缺了」才算可修；无单号汇总行也修不了（摊不回具体单据） */
    public static boolean isRepairable(VoucherGapRow row, Collection<String> transTypes) {
        boolean statusOk = VoucherGapService.MISSING.equals(row.getStatus())
                || VoucherGapService.VOIDED.equals(row.getStatus());
        if (!statusOk || !StringUtils.hasText(row.getBizNo())
                || nz(row.getInvAmount()).abs().compareTo(TOLERANCE) < 0) {
            return false;
        }
        // 已跨期重记账过：凭证落在 asOf 之后，这个时点本来就没凭证（M133 真机实证）。
        // 不认这条会让历史时点台账一直标「可修」，点下去也只是幂等跳过。
        // VOIDED 不受此限：重记账凭证后来又作废，凭证载体确实又缺了，必须允许再修。
        if (VoucherGapService.MISSING.equals(row.getStatus())
                && StringUtils.hasText(row.getRebookedVoucherNo())) {
            return false;
        }
        // VOIDED 照抄不挑族；MISSING 必须（族 + 流水类型）组合已登记（两行模板或多行模板），否则点下去只能失败
        return VoucherGapService.VOIDED.equals(row.getStatus())
                || hasTemplate(row.getFamily(), transTypes)
                || matchDocLines(row.getFamily(), transTypes) != null;
    }

    /** 不可修的具体原因（页面要能说清「为什么这张不能修」，不能只回「不支持」） */
    public static String whyNotRepairable(VoucherGapRow row, Collection<String> transTypes) {
        String status = row.getStatus();
        if (VoucherGapService.MISSING.equals(status) || VoucherGapService.VOIDED.equals(status)) {
            if (!StringUtils.hasText(row.getBizNo())) {
                return "没有业务单号，摊不回具体单据，只能人去核";
            }
            if (nz(row.getInvAmount()).abs().compareTo(TOLERANCE) < 0) {
                return "库存流水金额为 0，不需要凭证";
            }
            if (VoucherGapService.MISSING.equals(status) && StringUtils.hasText(row.getRebookedVoucherNo())) {
                return "已重记账过（凭证 " + row.getRebookedVoucherNo() + " 记在截止日之后），"
                        + "该时点本来就没有凭证；要让该时点有账请反关账后按原日期重记";
            }
            if (VoucherGapService.MISSING.equals(status)) {
                String family = row.getFamily();
                if (!TEMPLATES.containsKey(family) && !DOC_TEMPLATES.containsKey(family)) {
                    String reason = NOT_REGISTERED.get(family);
                    return "业务族「" + label(row) + "」" + (reason == null
                            ? "还没登记重记账模板（不猜科目），请人核"
                            : "不能自动补：" + reason);
                }
                return "这张单的流水类型（" + (transTypes == null || transTypes.isEmpty()
                        ? "未知" : String.join("、", transTypes))
                        + "）没有登记成一张凭证的口径，补一半会让单据仍不平，请人核";
            }
        }
        return "状态是 " + row.getStatusName() + "，重记账修不了（金额差/孤儿凭证要人去核）";
    }

    public StockGapRebookResult rebook(StockGapRebookRequest request) {
        LocalDate asOf = request.getAsOf() != null ? request.getAsOf() : LocalDate.now().minusDays(1);
        Set<String> want = new LinkedHashSet<>();
        if (request.getDocNos() != null) {
            for (String docNo : request.getDocNos()) {
                if (StringUtils.hasText(docNo)) {
                    want.add(docNo.trim());
                }
            }
        }
        StockGapRebookResult result = new StockGapRebookResult();
        result.setAsOf(asOf);

        VoucherGapResponse gap = voucherGapService.reconcile(asOf, null, SCAN_LIMIT);
        List<VoucherGapRow> rows = gap.getRows() == null ? List.of() : gap.getRows();

        // 已关账期间一次取回：逐单调 requireOpen 会在「生产族一张单两张凭证」时翻倍查库（设计 §3 D2）
        Set<String> closed = periodService.closedPeriods();

        // 点名但不在「可修」两类里的单号：如实说明修不了，不要静默跳过
        Map<String, VoucherGapRow> known = new LinkedHashMap<>();
        for (VoucherGapRow row : rows) {
            if (StringUtils.hasText(row.getBizNo())) {
                known.putIfAbsent(row.getBizNo(), row);
            }
        }
        if (!want.isEmpty()) {
            for (String docNo : want) {
                VoucherGapRow row = known.get(docNo);
                if (row == null) {
                    result.getItems().add(item(docNo, null, RESULT_SKIPPED, BigDecimal.ZERO, null,
                            "截止日台账里没有这张单（可能已平或不在扫描范围）"));
                } else if (!Boolean.TRUE.equals(row.getRepairable())) {
                    result.getItems().add(item(docNo, row.getStatus(), RESULT_SKIPPED,
                            nz(row.getInvAmount()), null, whyNotRepairable(row, transTypesOf(row))));
                }
            }
        }

        for (VoucherGapRow row : rows) {
            if (!Boolean.TRUE.equals(row.getRepairable())) {
                continue;
            }
            String docNo = row.getBizNo();
            if (!want.isEmpty() && !want.contains(docNo)) {
                continue;
            }
            result.getItems().addAll(rebookOne(row, closed));
        }

        tally(result);
        return result;
    }

    /** 该行涉及哪些流水类型（VOIDED 走照抄、不需要） */
    private Collection<String> transTypesOf(VoucherGapRow row) {
        if (VoucherGapService.VOIDED.equals(row.getStatus())) {
            return Set.of();
        }
        return transTypes(flowsOf(row));
    }

    private List<StockGapRebookResult.Item> rebookOne(VoucherGapRow row, Set<String> closed) {
        if (VoucherGapService.VOIDED.equals(row.getStatus())) {
            return List.of(rebookVoided(row, closed));
        }
        String docNo = row.getBizNo();
        List<InvTransaction> flows = flowsOf(row);
        Set<String> transTypes = transTypes(flows);
        List<VoucherTemplate> templates = matchTemplates(row.getFamily(), transTypes);
        if (!templates.isEmpty()) {
            List<StockGapRebookResult.Item> items = new ArrayList<>(templates.size());
            for (VoucherTemplate template : templates) {
                items.add(rebookWithTemplate(row, template, flows, closed));
            }
            return items;
        }
        // 多行族（M134）：金额从单据侧取，两条两行模板表达不了
        DocLinesTemplate docLines = matchDocLines(row.getFamily(), transTypes);
        if (docLines != null) {
            return List.of(rebookDocLines(row, docLines, closed));
        }
        return List.of(item(docNo, row.getStatus(), RESULT_FAILED, nz(row.getInvAmount()), null,
                whyNotRepairable(row, transTypes)));
    }

    /** MISSING：按一条模板出一张凭证（生产族两条模板 = 两张凭证） */
    private StockGapRebookResult.Item rebookWithTemplate(VoucherGapRow row, VoucherTemplate template,
                                                        List<InvTransaction> flows, Set<String> closed) {
        String docNo = row.getBizNo();
        String rebookBizNo = rebookBizNo(docNo);

        // 幂等按 (biz_type, biz_id)：uk_fin_voucher_biz 就是这个口径，biz_no 不再承担区分职责
        FinVoucher existed = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, template.voucherBizType())
                .eq(FinVoucher::getBizId, row.getBizId())
                .last("LIMIT 1"));
        if (existed != null) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED, nz(row.getInvAmount()), existed.getDocNo(),
                    "已重记账过（" + existed.getDocNo() + "，业务类型 " + template.voucherBizType() + "）");
        }

        List<InvTransaction> part = flows.stream()
                .filter(f -> template.transTypes().contains(f.getTransType()))
                .toList();
        BigDecimal signed = signedNet(part);
        if (signed.abs().compareTo(TOLERANCE) < 0) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED_ZERO, BigDecimal.ZERO, null,
                    "该段流水净额为 0，不需要凭证（坑 45：0 金额不能塞给 post）");
        }

        BigDecimal amount = signed.abs().setScale(4, RoundingMode.HALF_UP);
        // 只有 NET_BY_SIGN 才按净额符号定方向（盘点/修正：盘盈借存货、盘亏借待处理）。
        // FIXED 的模板已经把业务方向写死（采购退货 借2202/贷1405 本身就是出库），
        // 再按「出库类净额为负」翻转会把它记成 借1405/贷2202 —— 方向被翻两次（坑 44 的同一个坑）。
        boolean flip = template.mode() == Mode.NET_BY_SIGN && signed.signum() < 0;
        String debit = flip ? template.creditSubject() : template.debitSubject();
        String credit = flip ? template.debitSubject() : template.creditSubject();

        LocalDateTime occurred = part.stream()
                .map(InvTransaction::getTransTime)
                .filter(Objects::nonNull)
                .min(LocalDateTime::compareTo)
                .orElse(null);

        VoucherPostRequest.Line debitLine = new VoucherPostRequest.Line();
        debitLine.setSubjectCode(debit);
        debitLine.setSummary("重记账-" + docNo);
        debitLine.setDebitAmount(amount);
        VoucherPostRequest.Line creditLine = new VoucherPostRequest.Line();
        creditLine.setSubjectCode(credit);
        creditLine.setSummary("重记账-" + docNo);
        creditLine.setCreditAmount(amount);

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(template.voucherBizType());
        req.setBizId(row.getBizId());
        req.setBizNo(rebookBizNo);
        // 业务发生日，不是今天：补历史期间的账不能落到当期（坑 77 同源）；
        // 但原期间已关账时不能硬落（post 会整单拒绝），改记当期并留痕（M133 设计 §3 D1）
        Carried carried;
        try {
            carried = carried(occurred == null ? LocalDate.now() : occurred.toLocalDate(), closed);
        } catch (BusinessException e) {
            return item(docNo, row.getStatus(), RESULT_FAILED, amount, null, e.getMessage());
        }
        req.setVoucherDate(carried.date());
        req.setLines(List.of(debitLine, creditLine));
        req.setRemark("重记账：该单库存已动但凭证缺失（M132 " + row.getFamilyName() + "）"
                + carriedNote(carried, docNo));

        try {
            FinVoucher created = financeService.post(req);
            StockGapRebookResult.Item done = item(docNo, row.getStatus(), RESULT_CREATED, amount,
                    created.getDocNo(), req.getRemark());
            done.setCarriedFrom(carried.from());
            done.setCarriedTo(carried.to());
            return done;
        } catch (RuntimeException e) {
            log.warn("M132 重记账失败 {}（{}）：{}", docNo, template.voucherBizType(), e.getMessage());
            return item(docNo, row.getStatus(), RESULT_FAILED, amount, null, e.getMessage());
        }
    }

    /**
     * MISSING 多行族：金额全部取自单据侧，并按三条硬校验闸门（M134 设计 §3 D2）。
     *
     * <p>校验刻意从严：「单据金额与流水净额不一致」时<b>拒绝</b>而不是照单据补——台账金额来自流水，
     * 补一张与流水对不上的凭证比不补更难查（与坑 44 同源）。</p>
     */
    private StockGapRebookResult.Item rebookDocLines(VoucherGapRow row, DocLinesTemplate template,
                                                     Set<String> closed) {
        String docNo = row.getBizNo();
        BigDecimal invAmount = nz(row.getInvAmount()).abs().setScale(4, RoundingMode.HALF_UP);

        FinVoucher existed = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, template.voucherBizType())
                .eq(FinVoucher::getBizId, row.getBizId())
                .last("LIMIT 1"));
        if (existed != null) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED, invAmount, existed.getDocNo(),
                    "已重记账过（" + existed.getDocNo() + "，业务类型 " + template.voucherBizType() + "）");
        }

        DocSnapshot doc = loadDoc(template, row.getBizId());
        if (doc == null) {
            return item(docNo, row.getStatus(), RESULT_FAILED, invAmount, null,
                    "单据 " + docNo + " 查不到（可能已删除），不敢补");
        }
        if (!template.allowedStatus().contains(doc.status())) {
            return item(docNo, row.getStatus(), RESULT_FAILED, invAmount, null,
                    "单据状态是 " + doc.status() + "，只有 " + String.join("/", template.allowedStatus())
                            + " 才有凭证；给废单/未审核单据补账等于造假账");
        }
        BigDecimal primary = doc.value(template.primaryField()).setScale(4, RoundingMode.HALF_UP);
        if (primary.subtract(invAmount).abs().compareTo(TOLERANCE) > 0) {
            return item(docNo, row.getStatus(), RESULT_FAILED, invAmount, null,
                    "单据金额 " + primary.toPlainString() + " 与库存流水净额 " + invAmount.toPlainString()
                            + " 不一致（单据被改过？），补出来的凭证与流水对不上，请人核");
        }

        // 拼行：0 金额行不加（坑 35；与 SalesReturnService 的「整组跳过」同口径）
        List<VoucherPostRequest.Line> lines = new ArrayList<>(template.lines().size());
        BigDecimal debit = BigDecimal.ZERO;
        BigDecimal credit = BigDecimal.ZERO;
        for (DocLine line : template.lines()) {
            BigDecimal amount = doc.value(line.field()).setScale(4, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) {
                continue;
            }
            VoucherPostRequest.Line entry = new VoucherPostRequest.Line();
            entry.setSubjectCode(line.subject());
            entry.setSummary("重记账-" + docNo + "-" + line.label());
            if (line.side() == Side.DEBIT) {
                entry.setDebitAmount(amount);
                debit = debit.add(amount);
            } else {
                entry.setCreditAmount(amount);
                credit = credit.add(amount);
            }
            lines.add(entry);
        }
        if (lines.isEmpty()) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED_ZERO, BigDecimal.ZERO, null,
                    "单据金额全为 0，不需要凭证（坑 45：0 金额不能塞给 post）");
        }
        if (debit.subtract(credit).abs().compareTo(TOLERANCE) > 0) {
            return item(docNo, row.getStatus(), RESULT_FAILED, invAmount, null,
                    "单据自身金额不平（借方 " + debit.toPlainString() + " / 贷方 " + credit.toPlainString()
                            + "），单据数据有问题，请人核");
        }

        Carried carried;
        try {
            carried = carried(doc.date() == null ? LocalDate.now() : doc.date(), closed);
        } catch (BusinessException e) {
            return item(docNo, row.getStatus(), RESULT_FAILED, debit, null, e.getMessage());
        }

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(template.voucherBizType());
        req.setBizId(row.getBizId());
        req.setBizNo(rebookBizNo(docNo));
        req.setVoucherDate(carried.date());
        req.setLines(lines);
        req.setRemark("重记账：该单库存已动但凭证缺失（M134 " + row.getFamilyName() + "，按单据金额补多行）"
                + carriedNote(carried, docNo));
        try {
            FinVoucher created = financeService.post(req);
            StockGapRebookResult.Item done = item(docNo, row.getStatus(), RESULT_CREATED, debit,
                    created.getDocNo(), req.getRemark());
            done.setCarriedFrom(carried.from());
            done.setCarriedTo(carried.to());
            return done;
        } catch (RuntimeException e) {
            log.warn("M134 多行重记账失败 {}（{}）：{}", docNo, template.voucherBizType(), e.getMessage());
            return item(docNo, row.getStatus(), RESULT_FAILED, debit, null, e.getMessage());
        }
    }

    /** 单据侧金额快照：金额按 {@link DocField} 取名，该族用不上的字段取 0 */
    private record DocSnapshot(String status, LocalDate date, Map<DocField, BigDecimal> values) {
        BigDecimal value(DocField field) {
            return values.getOrDefault(field, BigDecimal.ZERO);
        }
    }

    /** 按模板取单据金额；单据不存在（已删）返回 null（M134 设计 §3 D6） */
    private DocSnapshot loadDoc(DocLinesTemplate template, Long bizId) {
        if ("SALES_RETURN".equals(template.voucherBizType())) {
            GapDocAmountMapper.SalesReturnAmount doc = gapDocMapper.selectSalesReturn(bizId);
            if (doc == null) {
                return null;
            }
            return new DocSnapshot(doc.getStatus(), doc.getBizDate(), Map.of(
                    DocField.COST, nz(doc.getTotalCost()),
                    DocField.AMOUNT, nz(doc.getTotalAmount())));
        }
        GapDocAmountMapper.SubcontractReceiptAmount doc = gapDocMapper.selectSubcontractReceipt(bizId);
        if (doc == null) {
            return null;
        }
        return new DocSnapshot(doc.getStatus(), doc.getBizDate(), Map.of(
                DocField.COMPONENT, nz(doc.getComponentCostAmount()),
                DocField.PROCESSING, nz(doc.getProcessingAmount()),
                DocField.TOTAL, nz(doc.getTotalAmount())));
    }

    /** VOIDED：照抄原 VOID 凭证的分录（单张，M131 原样保留） */
    private StockGapRebookResult.Item rebookVoided(VoucherGapRow row, Set<String> closed) {
        String docNo = row.getBizNo();
        BigDecimal invAmount = nz(row.getInvAmount()).abs().setScale(4, RoundingMode.HALF_UP);
        String rebookBizNo = rebookBizNo(docNo);

        // VOIDED 必须按 biz_no 查：原 VOID 凭证还占着 (biz_type, biz_id)（腾坑发生在 post 之前），
        // 按 id 查会把「原作废凭证」当成「已经重记账过」，于是永远跳过、这张单永久修不了
        FinVoucher existed = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizNo, rebookBizNo)
                .last("LIMIT 1"));
        if (existed != null) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED, nz(row.getInvAmount()),
                    existed.getDocNo(), "已重记账过（" + existed.getDocNo() + "），原凭证 "
                            + (isVoid(existed) ? "已作废，请人核" : "有效"));
        }
        if (invAmount.compareTo(TOLERANCE) < 0) {
            return item(docNo, row.getStatus(), RESULT_SKIPPED_ZERO, BigDecimal.ZERO, null,
                    "库存流水金额为 0，不需要凭证（坑 45：0 金额不能塞给 post）");
        }

        VoucherPostRequest req;
        FinVoucher tombstoned = null;
        Carried carried = null;
        try {
            FinVoucher original = originalOf(row);
            // 作废凭证的日期往往比缺凭证更早，撞已关账的概率更高（M133 设计 §3 D5）
            carried = carried(original.getVoucherDate(), closed);
            req = buildFromVoidVoucher(row, rebookBizNo, original);
            req.setVoucherDate(carried.date());
            req.setRemark(req.getRemark() + carriedNote(carried, docNo));
            // 腾坑必须在 post 之前：唯一索引挡的是「同一 (族, biz_id) 已有凭证」
            tombstoned = tombstone(original);
        } catch (BusinessException e) {
            return item(docNo, row.getStatus(), RESULT_FAILED, nz(row.getInvAmount()), null, e.getMessage());
        }
        try {
            FinVoucher created = financeService.post(req);
            StockGapRebookResult.Item done = item(docNo, row.getStatus(), RESULT_CREATED,
                    nz(row.getInvAmount()), created.getDocNo(), req.getRemark());
            done.setCarriedFrom(carried.from());
            done.setCarriedTo(carried.to());
            return done;
        } catch (RuntimeException e) {
            // 墓碑要挪回来，否则下一次重记账找不到原作废凭证，这张单就永久修不了了
            if (tombstoned != null) {
                restoreTombstone(tombstoned);
            }
            log.warn("M131 重记账失败 {}：{}", docNo, e.getMessage());
            return item(docNo, row.getStatus(), RESULT_FAILED, nz(row.getInvAmount()), null, e.getMessage());
        }
    }

    /**
     * 落账日期：原期间未关账 → 用原日期；原期间已关账 → 记入当期（M133，{@code docs/stock-gap-rebook-carry-forward-design.md} §3 D1）。
     *
     * <p>为什么必须跨期：{@code FinanceService.post} 对非期末结转类凭证一律 {@code requireOpen(voucherDate)}，
     * 而重记账用的 biz_type 都不在豁免名单里。原期间一关，历史缺口每张都只能返回
     * 「期间 X 已关账」——用户唯一的出路变成反关账整个月，代价与金额完全不成比例。
     * 跨期记当期是准则允许的做法（前期漏记计入本期），溯源靠凭证备注与原单号。</p>
     *
     * <p>为什么不落「原期间期末」或别的历史日：落到任何<b>已经出过报表</b>的月份，等于偷偷改历史，
     * 报表口径会静默漂移。落今天则只影响当期。</p>
     */
    private Carried carried(LocalDate original, Set<String> closed) {
        LocalDate today = LocalDate.now();
        LocalDate base = original == null ? today : original;
        String from = FinPeriodService.periodOf(base);
        if (!closed.contains(from)) {
            return new Carried(base, null, null);
        }
        String to = FinPeriodService.periodOf(today);
        if (closed.contains(to)) {
            // 当期也关了：账期被整体冻结或误操作，这里不替用户做决定
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "原期间 " + from + " 与当期 " + to + " 均已关账，请先反关账 " + to + " 再重记账");
        }
        return new Carried(today, from, to);
    }

    /** 跨期说明拼进凭证备注：审计要能从当期凭证反查到原期间与原单号 */
    private static String carriedNote(Carried carried, String docNo) {
        if (!carried.crossed()) {
            return "";
        }
        return "；原期间 " + carried.from() + " 已关账，跨期记入 " + carried.to() + "（原单号 " + docNo + "）";
    }

    /** @param from 原期间（未跨期时 null） @param to 落账期间（未跨期时 null） */
    private record Carried(LocalDate date, String from, String to) {
        boolean crossed() {
            return from != null;
        }
    }

    /**
     * 重记账凭证的 {@code biz_no}：单据号 + {@code -REBOOK}。
     *
     * <p><b>不把凭证业务类型拼进来</b>：{@code fin_voucher.biz_no} 是 {@code VARCHAR(32)}，而
     * {@code PURCHASE_SUBCONTRACT_ISSUE} 这类类型名本身就有 27 个字符，拼上单号直接超长
     * （真机报 {@code value too long for type character varying(32)}，一张凭证都写不进去）。
     * 一张单要出两张凭证时，「哪一张是哪一张」由 {@code (biz_type, biz_id)} 区分——
     * 这本来就是 {@code uk_fin_voucher_biz} 的口径，不需要 biz_no 再重复一次。</p>
     */
    static String rebookBizNo(String docNo) {
        String bizNo = docNo + REBOOK_SUFFIX;
        if (bizNo.length() <= BIZ_NO_MAX) {
            return bizNo;
        }
        return docNo.substring(0, BIZ_NO_MAX - REBOOK_SUFFIX.length()) + REBOOK_SUFFIX;
    }

    /** 该单的库存流水：按族的全部别名 biz_type + 业务 id 取（生产族流水侧有两种 biz_type） */
    private List<InvTransaction> flowsOf(VoucherGapRow row) {
        if (row.getBizId() == null) {
            return List.of();
        }
        LambdaQueryWrapper<InvTransaction> query = new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizId, row.getBizId())
                .in(InvTransaction::getTransType, TransTypeScope.BOOKED_TYPES)
                .orderByAsc(InvTransaction::getId);
        Set<String> bizTypes = VoucherBizFamily.bizTypesOf(row.getFamily());
        if (StringUtils.hasText(row.getBizType())) {
            // 有族的别名集合就按集合取（同一工单的领料/完工可能来自两种 biz_type），否则按行上的 bizType
            query.in(InvTransaction::getBizType, bizTypes.isEmpty() ? Set.of(row.getBizType()) : bizTypes);
        }
        return transactionMapper.selectList(query);
    }

    private static Set<String> transTypes(List<InvTransaction> flows) {
        Set<String> types = new LinkedHashSet<>();
        for (InvTransaction flow : flows) {
            if (StringUtils.hasText(flow.getTransType())) {
                types.add(flow.getTransType());
            }
        }
        return types;
    }

    /**
     * 一组流水的带符号净额：<b>入 +、出 −</b>，与台账 {@code invAmount}（{@code SIGNED_AMOUNT}）同一口径。
     *
     * <p>符号<b>按 {@code quantity} 的正负判</b>，不是按 {@code cost_amount} 的符号（流水里它恒为正），
     * 也不是再拿一份「哪些类型算出库」的集合去判——台账 SQL 用的就是 {@code quantity}
     * （{@code CASE WHEN quantity > 0 THEN cost ELSE -cost}），这里必须与它逐字同源，
     * 否则「台账记 −120、重记账按 +120」会让补出来的凭证金额与缺口对不上（AGENTS 坑 44 的同一原则）。</p>
     */
    private static BigDecimal signedNet(List<InvTransaction> flows) {
        BigDecimal net = BigDecimal.ZERO;
        for (InvTransaction flow : flows) {
            BigDecimal cost = nz(flow.getCostAmount());
            net = nz(flow.getQuantity()).signum() < 0 ? net.subtract(cost) : net.add(cost);
        }
        return net;
    }

    /** 原 VOID 凭证挪成墓碑：biz_id 转负、biz_no 加后缀，腾出唯一索引的坑 */
    private FinVoucher tombstone(FinVoucher original) {
        FinVoucher patch = new FinVoucher();
        patch.setId(original.getId());
        patch.setBizId(-Math.abs(original.getBizId()));
        patch.setBizNo(original.getBizNo() + VOID_SUFFIX);
        patch.setRemark((StringUtils.hasText(original.getRemark()) ? original.getRemark() + "；" : "")
                + "已作废，biz_id 转负不再参与单据级对账（M131）");
        voucherMapper.updateById(patch);
        return original;
    }

    /** post 失败时把墓碑挪回原状（补偿，非事务） */
    private void restoreTombstone(FinVoucher original) {
        FinVoucher patch = new FinVoucher();
        patch.setId(original.getId());
        patch.setBizId(Math.abs(original.getBizId()));
        String bizNo = original.getBizNo();
        patch.setBizNo(bizNo.endsWith(VOID_SUFFIX) ? bizNo.substring(0, bizNo.length() - VOID_SUFFIX.length()) : bizNo);
        voucherMapper.updateById(patch);
    }

    private FinVoucher originalOf(VoucherGapRow row) {
        FinVoucher original = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, row.getBizType())
                .eq(FinVoucher::getBizId, row.getBizId())
                .eq(FinVoucher::getStatus, "VOID")
                .orderByDesc(FinVoucher::getId)
                .last("LIMIT 1"));
        if (original == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "原作废凭证已找不到，无法照抄，请人核");
        }
        return original;
    }

    /** VOIDED：照抄原 VOID 凭证的分录（科目 / 借贷 / 摘要逐行搬），不重算金额；日期由调用方按跨期口径给 */
    private VoucherPostRequest buildFromVoidVoucher(VoucherGapRow row, String rebookBizNo, FinVoucher original) {
        List<FinVoucherLine> originalLines = lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, original.getId())
                .orderByAsc(FinVoucherLine::getLineNo));
        if (originalLines.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND,
                    "原作废凭证 " + original.getDocNo() + " 没有分录，无法照抄");
        }
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        for (FinVoucherLine line : originalLines) {
            VoucherPostRequest.Line copy = new VoucherPostRequest.Line();
            copy.setSubjectCode(line.getSubjectCode());
            copy.setSummary(StringUtils.hasText(line.getSummary()) ? line.getSummary() : "重记账-" + row.getBizNo());
            copy.setDebitAmount(nz(line.getDebitAmount()));
            copy.setCreditAmount(nz(line.getCreditAmount()));
            lines.add(copy);
        }
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(row.getBizType());
        // 用原单据 biz_id：原 VOID 凭证已腾到负数段，坑位空出来了，
        // 落回原单据名下账才能被台账算进这张单（见类注释「腾坑」）
        req.setBizId(row.getBizId());
        req.setBizNo(rebookBizNo);
        req.setLines(lines);
        req.setRemark("重记账：原凭证 " + original.getDocNo() + " 已作废，库存与单据仍在（M131）");
        return req;
    }

    private void tally(StockGapRebookResult result) {
        long repaired = 0;
        long skipped = 0;
        long zero = 0;
        long failed = 0;
        long carriedForward = 0;
        BigDecimal amount = BigDecimal.ZERO;
        for (StockGapRebookResult.Item item : result.getItems()) {
            if (RESULT_CREATED.equals(item.getResult())) {
                repaired++;
                amount = amount.add(nz(item.getAmount()));
                if (item.getCarriedFrom() != null) {
                    carriedForward++;
                }
            } else if (RESULT_SKIPPED.equals(item.getResult())) {
                skipped++;
            } else if (RESULT_SKIPPED_ZERO.equals(item.getResult())) {
                zero++;
            } else if (RESULT_FAILED.equals(item.getResult())) {
                failed++;
            }
        }
        result.setRepaired(repaired);
        result.setSkipped(skipped);
        result.setSkippedZeroAmount(zero);
        result.setFailed(failed);
        result.setRequested(repaired + skipped + zero + failed);
        result.setRepairedAmount(amount);
        result.setCarriedForward(carriedForward);
        result.setMessage("重记账 " + repaired + " 张凭证（合计 "
                + amount.setScale(2, RoundingMode.HALF_UP).toPlainString() + "）"
                + (carriedForward > 0
                        ? "，其中 " + carriedForward + " 张因原期间已关账记入当期 " + FinPeriodService.periodOf(LocalDate.now())
                        : "")
                + "，跳过 " + skipped + " 张已存在、" + zero + " 张 0 金额，" + failed + " 张失败");
    }

    private static StockGapRebookResult.Item item(String docNo, String action, String result,
                                                  BigDecimal amount, String voucherDocNo, String reason) {
        StockGapRebookResult.Item item = new StockGapRebookResult.Item();
        item.setDocNo(docNo);
        item.setAction(action);
        item.setResult(result);
        item.setAmount(nz(amount));
        item.setVoucherDocNo(voucherDocNo);
        item.setReason(reason);
        return item;
    }

    private static String label(VoucherGapRow row) {
        return StringUtils.hasText(row.getFamilyName()) ? row.getFamilyName() : row.getFamily();
    }

    private static boolean isVoid(FinVoucher voucher) {
        return "VOID".equals(voucher.getStatus());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
