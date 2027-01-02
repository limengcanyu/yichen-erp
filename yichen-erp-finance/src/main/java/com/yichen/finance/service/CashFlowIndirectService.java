package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.CashFlowIndirect;
import com.yichen.finance.dto.CashFlowIndirectRow;
import com.yichen.finance.dto.SubjectChange;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 现金流量表——间接法（净利润调节表）。
 *
 * <p>核心口径（<b>D1</b>，见 docs/cash-flow-indirect-design.md §2）：
 * <pre>
 *   经营活动净额 = 净利润 + Σ(经营类、非现金、非损益科目的 贷−借)
 * </pre>
 * 推导：对每张凭证「Σ借 = Σ贷」，把科目分成 现金 / 损益(6 开头) / 其他，
 * 得 {@code Δ现金 = 净利润 + Σ其他(贷−借)}；再把「其他」拆成经营类 K 与投资筹资类 I，
 * 并利用「含现金凭证里投资筹资净额 = −Σ_I(贷−借)」，即得经营净额 = 净利润 + Σ_K。
 * <b>全程不倒挤</b>，所以 {@code diff} 有真实校验含义。
 *
 * <p>三组取数规则（§3）：
 * <ol>
 *   <li><b>营运资本</b>（存货 / 经营性应收 / 经营性应付）：取<b>全部凭证</b>。
 *       赊销（无现金）与收款（有现金）都是应收的真实变动，只看无现金凭证会漏掉收款。</li>
 *   <li><b>长期资产</b>（1601/1602/1701/1702/1801）：取<b>无现金凭证</b>。
 *       现金购建与赊购设备都在 1601 借方，但前者是投资现金流、后者不是。</li>
 *   <li><b>其余科目</b>：取<b>无现金凭证</b>，全部进「其他经营性项目的变动」行。</li>
 * </ol>
 *
 * <p>排除 {@code OPENING}（建账灌余额，不是本期业务）与 {@code PERIOD_CLOSING}（结转会把损益清零）。
 */
@Service
@RequiredArgsConstructor
public class CashFlowIndirectService {

    // ---- 营运资本：全部凭证
    /**
     * 存货类营运资本科目。
     * <p><b>1471 存货跌价准备必须在清单里</b>（M73 D12）：计提跌价是「借 6702 贷 1471」的无现金凭证，
     * 1471 不放进来就会掉进「其他」行，而「其他」是给「账没分类清楚」的科目兜底的 —— 1471 的分类明明很明确
     * （存货类营运资本、经营活动）。放进来后：计提期存货类合计下降 = 经营现金流的加回项，转回期反向。
     * <p>已知缺口（M52 遗留，本里程碑刻意不补）：{@code 1408 委外加工物资} 与 {@code 5101 制造费用}
     * 也不在清单里。补它们会改变历史期间的间接法数字，属于「改口径」不是「加功能」，需要单独一个里程碑。
     */
    private static final List<String> INVENTORY_CODES = List.of("1403", "1404", "1405", "1406", "5001", "5002", "1471");
    private static final List<String> AR_CODES = List.of("1122", "1123", "1221", "1121");
    // 应交税费含 M144 的增值税明细科目 2221-01/2221-02 与 M148 的附加 2221-03/04/05、M149 的
    // 未交增值税 2221-06（精确匹配，漏列会让这些科目变成「其他」调节项）
    private static final List<String> AP_CODES = List.of("2202", "2203", "2211", "2221", "2221-01", "2221-02",
            "2221-03", "2221-04", "2221-05", "2221-06", "2221-07", "2241", "2201");

    // ---- 长期资产：无现金凭证
    /** 计提折旧/摊销记贷方（1602 累计折旧、1702 累计摊销、1801 长期待摊费用） */
    private static final List<String> AMORTIZE_CODES = List.of("1602", "1702", "1801");
    /** 处置时长期资产原值走贷方 */
    private static final List<String> DISPOSAL_ASSET_CODES = List.of("1601", "1701");
    /** 处置时已提折旧/摊销走借方 */
    private static final List<String> DISPOSAL_DEPR_CODES = List.of("1602", "1702");

    /** 已被上面清单覆盖的科目，其余一律进「其他」行 */
    private static final Set<String> MAPPED = new LinkedHashSet<>();

    static {
        MAPPED.addAll(INVENTORY_CODES);
        MAPPED.addAll(AR_CODES);
        MAPPED.addAll(AP_CODES);
        MAPPED.addAll(AMORTIZE_CODES);
        MAPPED.addAll(DISPOSAL_ASSET_CODES);
    }

    private static final int IN_CHUNK = 500;
    private static final int SCALE = 4;
    /** 与直接法勾稽的容差：界面金额 2 位小数，按显示精度取 0.01（AGENTS.md 坑 42） */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private static final String KEY_NET_PROFIT = "NET_PROFIT";
    private static final String KEY_DEPRECIATION = "DEPRECIATION";
    private static final String KEY_DISPOSAL = "DISPOSAL";
    private static final String KEY_INVENTORY = "INVENTORY";
    private static final String KEY_AR = "AR";
    private static final String KEY_AP = "AP";
    private static final String KEY_OTHER = "OTHER";
    private static final String KEY_OPERATING_NET = "OPERATING_NET";

    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinAccountMapper accountMapper;
    private final ProfitStatementService profitStatementService;

    /**
     * @param directOperatingNet 直接法算出的经营活动净额，只用于对照，不参与本表计算
     */
    public CashFlowIndirect build(LocalDate from, LocalDate to, BigDecimal directOperatingNet) {
        if (from == null || to == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "间接法需要完整的报表区间");
        }

        List<FinAccount> accounts = accountMapper.selectList(null);
        Map<String, FinAccount> byCode = accounts.stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));
        Set<String> cashCodes = accounts.stream()
                .filter(a -> Boolean.TRUE.equals(a.getIsCash()))
                .map(FinAccount::getCode)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<String, Acc> all = new HashMap<>();
        Map<String, Acc> noCash = new HashMap<>();
        accumulate(from, to, cashCodes, all, noCash);

        // 起点：净利润（复用 M51，已排除结转，不重算损益）
        // checkFuture=false：报表接口的「不能查未来期间」不该约束报表之间的组合取数
        BigDecimal netProfit = nvl(profitStatementService.build(from, to, false)
                .getMetrics().getNetProfit());

        BigDecimal depreciation = sumCredit(noCash, AMORTIZE_CODES);
        BigDecimal disposal = sumCredit(noCash, DISPOSAL_ASSET_CODES)
                .subtract(sumDebit(noCash, DISPOSAL_DEPR_CODES));
        BigDecimal inventory = sumNet(all, INVENTORY_CODES);
        BigDecimal ar = sumNet(all, AR_CODES);
        BigDecimal ap = sumNet(all, AP_CODES);

        List<SubjectChange> otherDetail = new ArrayList<>();
        BigDecimal other = BigDecimal.ZERO;
        for (Map.Entry<String, Acc> e : noCash.entrySet()) {
            if (!isOtherCode(e.getKey(), byCode, cashCodes)) continue;
            BigDecimal amount = scale(e.getValue().net());
            if (amount.signum() == 0) continue;
            other = other.add(amount);
            FinAccount acc = byCode.get(e.getKey());
            SubjectChange sc = new SubjectChange();
            sc.setSubjectCode(e.getKey());
            sc.setSubjectName(acc == null ? e.getKey() : acc.getName());
            sc.setAmount(amount);
            otherDetail.add(sc);
        }
        otherDetail.sort(Comparator.comparing(SubjectChange::getSubjectCode));
        other = scale(other);

        BigDecimal operatingNet = netProfit.add(depreciation).add(disposal)
                .add(inventory).add(ar).add(ap).add(other);
        BigDecimal direct = nvl(directOperatingNet);
        BigDecimal diff = operatingNet.subtract(direct);

        List<CashFlowIndirectRow> rows = List.of(
                CashFlowIndirectRow.of(KEY_NET_PROFIT, "一、净利润", scale(netProfit), 1),
                CashFlowIndirectRow.of(KEY_DEPRECIATION, "加：固定资产折旧、无形资产摊销、长期待摊费用摊销", scale(depreciation), 1),
                CashFlowIndirectRow.of(KEY_DISPOSAL, "加：处置长期资产的净损失（减：净收益）", scale(disposal), 1),
                CashFlowIndirectRow.of(KEY_INVENTORY, "存货的减少（减：增加）", scale(inventory), 1),
                CashFlowIndirectRow.of(KEY_AR, "经营性应收项目的减少（减：增加）", scale(ar), 1),
                CashFlowIndirectRow.of(KEY_AP, "经营性应付项目的增加（减：减少）", scale(ap), 1),
                CashFlowIndirectRow.of(KEY_OTHER, "其他经营性项目的变动", scale(other), 1),
                CashFlowIndirectRow.of(KEY_OPERATING_NET, "经营活动产生的现金流量净额", scale(operatingNet), 2)
        );

        CashFlowIndirect view = new CashFlowIndirect();
        view.setFrom(from);
        view.setTo(to);
        view.setRows(rows);
        view.setNetProfit(scale(netProfit));
        view.setOperatingNet(scale(operatingNet));
        view.setDirectOperatingNet(scale(direct));
        view.setDiff(scale(diff));
        view.setReconciled(diff.abs().compareTo(TOLERANCE) < 0);
        view.setOtherDetail(otherDetail);
        return view;
    }

    // ---------------------------------------------------------------- 取数

    /** 区间内凭证按科目累加：{@code all} 含全部凭证，{@code noCash} 只含「没有现金分录」的凭证 */
    private void accumulate(LocalDate from, LocalDate to, Set<String> cashCodes,
                            Map<String, Acc> all, Map<String, Acc> noCash) {
        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        vw.ge(FinVoucher::getVoucherDate, from);
        vw.le(FinVoucher::getVoucherDate, to);
        // OPENING 是建账灌余额、PERIOD_CLOSING 会把损益清零，两者都不是本期业务
        vw.and(w -> w.isNull(FinVoucher::getBizType)
                .or().notIn(FinVoucher::getBizType,
                        List.of(FinanceService.BIZ_TYPE_OPENING, FinanceService.BIZ_TYPE_PERIOD_CLOSING)));
        List<Long> ids = voucherMapper.selectList(vw).stream()
                .map(FinVoucher::getId).collect(Collectors.toList());
        if (ids.isEmpty()) return;

        for (List<FinVoucherLine> lines : loadLines(ids).values()) {
            boolean hasCash = false;
            for (FinVoucherLine line : lines) {
                if (cashCodes.contains(line.getSubjectCode())) {
                    hasCash = true;
                    break;
                }
            }
            for (FinVoucherLine line : lines) {
                BigDecimal debit = nvl(line.getDebitAmount());
                BigDecimal credit = nvl(line.getCreditAmount());
                all.computeIfAbsent(line.getSubjectCode(), k -> new Acc()).add(debit, credit);
                if (!hasCash) {
                    noCash.computeIfAbsent(line.getSubjectCode(), k -> new Acc()).add(debit, credit);
                }
            }
        }
    }

    private Map<Long, List<FinVoucherLine>> loadLines(List<Long> voucherIds) {
        Map<Long, List<FinVoucherLine>> result = new HashMap<>();
        for (int i = 0; i < voucherIds.size(); i += IN_CHUNK) {
            List<Long> chunk = voucherIds.subList(i, Math.min(i + IN_CHUNK, voucherIds.size()));
            LambdaQueryWrapper<FinVoucherLine> lw = new LambdaQueryWrapper<>();
            lw.in(FinVoucherLine::getVoucherId, chunk);
            for (FinVoucherLine line : lineMapper.selectList(lw)) {
                result.computeIfAbsent(line.getVoucherId(), k -> new ArrayList<>()).add(line);
            }
        }
        return result;
    }

    /**
     * 是否属于「其余科目」：非现金、非损益（6 开头）、非权益、且不在任何清单里。
     * <p>
     * 判据同时看编码前缀与 category，是因为 5 开头的成本类（5001/5002）category 是 EXPENSE
     * 但不是损益（AGENTS.md 坑 66）；它们已在存货清单里，这里只看掉落网的科目。
     */
    private boolean isOtherCode(String code, Map<String, FinAccount> byCode, Set<String> cashCodes) {
        if (cashCodes.contains(code)) return false;
        if (code == null || code.startsWith("6")) return false;
        FinAccount acc = byCode.get(code);
        if (acc != null && "EQUITY".equals(acc.getCategory())) return false;
        return !MAPPED.contains(code);
    }

    // ---------------------------------------------------------------- 工具

    private static BigDecimal sumCredit(Map<String, Acc> map, List<String> codes) {
        return codes.stream()
                .map(map::get).filter(a -> a != null)
                .map(a -> a.credit).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal sumDebit(Map<String, Acc> map, List<String> codes) {
        return codes.stream()
                .map(map::get).filter(a -> a != null)
                .map(a -> a.debit).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 贷 − 借：资产类为负（增加即现金流出），负债类为正（增加即现金流入），方向统一 */
    private static BigDecimal sumNet(Map<String, Acc> map, List<String> codes) {
        return codes.stream()
                .map(map::get).filter(a -> a != null)
                .map(Acc::net).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal nvl(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return nvl(v).setScale(SCALE, RoundingMode.HALF_UP);
    }

    private static final class Acc {
        private BigDecimal debit = BigDecimal.ZERO;
        private BigDecimal credit = BigDecimal.ZERO;

        void add(BigDecimal d, BigDecimal c) {
            debit = debit.add(d);
            credit = credit.add(c);
        }

        BigDecimal net() {
            return credit.subtract(debit);
        }
    }
}
