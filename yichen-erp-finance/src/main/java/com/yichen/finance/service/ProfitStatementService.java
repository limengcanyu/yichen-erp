package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ProfitStatementMetrics;
import com.yichen.finance.dto.ProfitStatementRow;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.UnmappedSubject;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 利润表（损益表）：期间发生额口径，两列（本期 / 本年累计），三层小计（营业利润 / 利润总额 / 净利润）。
 * <p>口径见 docs/profit-statement-design.md §6，八条里最容易改坏的是：
 * <ol>
 *   <li><b>必须排除期末结转损益凭证</b>（{@code PERIOD_CLOSING}）：结转凭证是「借 6001 / 贷 4103」，
 *       算进发生额会让收入借方多一笔、净利润直接归零。注意 {@link FinanceService#subjectBalance} <b>不排除</b>它
 *       （资产负债表的余额口径需要它），所以本服务自己查凭证行，不复用 subjectBalance。</li>
 *   <li>收入取贷方净额、费用取借方净额，红字冲销天然扣减，不做任何特判。</li>
 *   <li>三个小计由行项目加总得出，不许各算一遍（否则改一行明细就会差几分钱而没人发现）。</li>
 *   <li>损益类判据是「科目编码 6 开头」，<b>不是 category=EXPENSE</b>——5001/5002 生产成本也是 EXPENSE，
 *       但它们是在制品（存货），不属于损益，混进来会让净利润随在制品余额漂移。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfitStatementService {

    private static final String INCOME = "INCOME";
    private static final String EXPENSE = "EXPENSE";
    private static final String SUBTOTAL = "SUBTOTAL";
    private static final int IN_CHUNK = 500;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper voucherLineMapper;
    private final FinAccountMapper accountMapper;

    /** 报表行定义。codes 为空的两种：小计行（值由 add/sub 表算出）、UNMAPPED 行（值由未映射科目汇总）。 */
    private record RowDef(String key, String name, String kind, List<String> codes, int level, boolean subtotal) {
    }

    private static final List<RowDef> ROWS = List.of(
            new RowDef("REVENUE", "一、营业收入", INCOME, List.of("6001", "6051"), 0, false),
            new RowDef("REVENUE_MAIN", "其中：主营业务收入", INCOME, List.of("6001"), 1, false),
            new RowDef("REVENUE_OTHER", "其他业务收入", INCOME, List.of("6051"), 2, false),
            new RowDef("COST", "减：营业成本", EXPENSE, List.of("6401", "6402"), 0, false),
            new RowDef("COST_MAIN", "其中：主营业务成本", EXPENSE, List.of("6401"), 1, false),
            new RowDef("COST_OTHER", "其他业务成本", EXPENSE, List.of("6402"), 2, false),
            new RowDef("TAX", "税金及附加", EXPENSE, List.of("6403"), 1, false),
            new RowDef("SELLING", "销售费用", EXPENSE, List.of("6601"), 1, false),
            new RowDef("ADMIN", "管理费用", EXPENSE, List.of("6602"), 1, false),
            new RowDef("RD", "研发费用", EXPENSE, List.of("6603"), 1, false),
            new RowDef("FINANCE_EXP", "财务费用", EXPENSE, List.of("6604"), 1, false),
            new RowDef("OTHER_INCOME", "加：其他收益", INCOME, List.of("6117"), 1, false),
            new RowDef("INVEST", "投资收益", INCOME, List.of("6111"), 1, false),
            new RowDef("DISPOSAL", "资产处置收益", INCOME, List.of("6115"), 1, false),
            new RowDef("UNMAPPED", "其他损益（未映射）", INCOME, List.of(), 1, false),
            new RowDef("OPERATING_PROFIT", "二、营业利润", SUBTOTAL, List.of(), 0, true),
            new RowDef("NON_OP_INCOME", "加：营业外收入", INCOME, List.of("6301"), 0, false),
            new RowDef("NON_OP_EXPENSE", "减：营业外支出", EXPENSE, List.of("6711"), 0, false),
            new RowDef("TOTAL_PROFIT", "三、利润总额", SUBTOTAL, List.of(), 0, true),
            new RowDef("INCOME_TAX", "减：所得税费用", EXPENSE, List.of("6801"), 0, false),
            new RowDef("NET_PROFIT", "四、净利润", SUBTOTAL, List.of(), 0, true)
    );

    /** 营业利润 = 下列「加项」之和 − 下列「减项」之和（都取自行项目，不查库） */
    private static final List<String> OPERATING_ADD = List.of("REVENUE", "OTHER_INCOME", "INVEST", "DISPOSAL", "UNMAPPED");
    private static final List<String> OPERATING_SUB = List.of("COST", "TAX", "SELLING", "ADMIN", "RD", "FINANCE_EXP");

    /** 已被模板覆盖的科目（含 6115：科目暂不存在，但将来补上时自动落「资产处置收益」行） */
    private static final Set<String> MAPPED_CODES = ROWS.stream()
            .flatMap(r -> r.codes().stream())
            .collect(Collectors.toCollection(LinkedHashSet::new));

    public ProfitStatementView build(LocalDate from, LocalDate to) {
        return build(from, to, true);
    }

    /**
     * @param checkFuture 是否拦「截止日晚于今天」。报表接口传 {@code true}（用户误选未来期间要提示），
     *                    现金流量表间接法（M52）按任意区间取净利润时必须传 {@code false}
     */
    public ProfitStatementView build(LocalDate from, LocalDate to, boolean checkFuture) {
        LocalDate end = to == null ? LocalDate.now() : to;
        if (checkFuture && end.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "截止日不能晚于今天");
        }
        LocalDate begin = from == null ? end.withDayOfMonth(1) : from;
        if (begin.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        LocalDate yearStart = end.withDayOfYear(1);

        Map<String, BigDecimal[]> currentSums = sumByRange(begin, end);
        Map<String, BigDecimal[]> ytdSums = sumByRange(yearStart, end);
        Map<String, FinAccount> accounts = loadAccounts();
        Map<String, String> categories = accounts.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey,
                        e -> e.getValue().getCategory() == null ? "" : e.getValue().getCategory(), (a, b) -> a));

        Set<String> unmappedCodes = detectUnmapped(currentSums, ytdSums);

        Map<String, BigDecimal> currentRowValues = computeRows(currentSums, unmappedCodes);
        Map<String, BigDecimal> ytdRowValues = computeRows(ytdSums, unmappedCodes);

        ProfitStatementView view = new ProfitStatementView();
        view.setFrom(begin);
        view.setTo(end);
        view.setYearStart(yearStart);

        List<ProfitStatementRow> rows = new ArrayList<>(ROWS.size());
        for (RowDef def : ROWS) {
            ProfitStatementRow row = new ProfitStatementRow();
            row.setKey(def.key());
            row.setName(def.name());
            row.setKind(def.kind());
            row.setLevel(def.level());
            row.setSubtotal(def.subtotal());
            row.setCurrent(currentRowValues.getOrDefault(def.key(), BigDecimal.ZERO));
            row.setYtd(ytdRowValues.getOrDefault(def.key(), BigDecimal.ZERO));
            rows.add(row);
        }
        view.setRows(rows);

        view.setMetrics(buildMetrics(currentRowValues, ytdRowValues));

        List<UnmappedSubject> unmapped = new ArrayList<>();
        for (String code : unmappedCodes) {
            BigDecimal[] cur = currentSums.get(code);
            BigDecimal[] cum = ytdSums.get(code);
            UnmappedSubject u = new UnmappedSubject();
            u.setSubjectCode(code);
            String category = categories.get(code);
            FinAccount account = accounts.get(code);
            u.setCategory(category);
            u.setSubjectName(account == null || account.getName() == null ? code : account.getName());
            u.setCurrent(scale(signedOf(cur, category)));
            u.setYtd(scale(signedOf(cum, category)));
            unmapped.add(u);
        }
        view.setUnmapped(unmapped);
        view.setBalanced(unmapped.isEmpty());
        return view;
    }

    // ---------------------------------------------------------------- 取数

    /** 区间内所有 POSTED 且非期末结转凭证的分录，按科目汇总 [借方合计, 贷方合计] */
    private Map<String, BigDecimal[]> sumByRange(LocalDate from, LocalDate to) {
        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        // 结转凭证是「损益 ↔ 4103」的搬运，算进发生额会让本期损益全部归零
        vw.ne(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING);
        if (from != null) vw.ge(FinVoucher::getVoucherDate, from);
        if (to != null) vw.le(FinVoucher::getVoucherDate, to);
        List<Long> ids = voucherMapper.selectList(vw).stream().map(FinVoucher::getId).collect(Collectors.toList());
        Map<String, BigDecimal[]> sums = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return sums;
        }
        for (int i = 0; i < ids.size(); i += IN_CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(i + IN_CHUNK, ids.size()));
            List<FinVoucherLine> lines = voucherLineMapper.selectList(
                    new LambdaQueryWrapper<FinVoucherLine>().in(FinVoucherLine::getVoucherId, chunk));
            for (FinVoucherLine line : lines) {
                if (line.getSubjectCode() == null) {
                    continue;
                }
                BigDecimal[] arr = sums.computeIfAbsent(line.getSubjectCode(),
                        k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
                arr[0] = arr[0].add(nullToZero(line.getDebitAmount()));
                arr[1] = arr[1].add(nullToZero(line.getCreditAmount()));
            }
        }
        return sums;
    }

    /** 6 开头（损益类）且有发生额、但不在模板里的科目 */
    private Set<String> detectUnmapped(Map<String, BigDecimal[]> currentSums, Map<String, BigDecimal[]> ytdSums) {
        Set<String> codes = new TreeSet<>();
        codes.addAll(currentSums.keySet());
        codes.addAll(ytdSums.keySet());
        Set<String> result = new TreeSet<>();
        for (String code : codes) {
            // 5 开头是成本类（5001 生产成本 / 5002 生产成本差异），属在制品不是损益；
            // 判据用编码前缀而不是 category，因为这两个科目的 category 也是 EXPENSE
            if (!code.startsWith("6") || MAPPED_CODES.contains(code)) {
                continue;
            }
            if (!isZero(currentSums.get(code)) || !isZero(ytdSums.get(code))) {
                result.add(code);
            }
        }
        return result;
    }

    /** 算全部非小计行的金额，再按公式求三个小计 */
    private Map<String, BigDecimal> computeRows(Map<String, BigDecimal[]> sums, Set<String> unmappedCodes) {
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        for (RowDef def : ROWS) {
            if (def.subtotal()) {
                continue;
            }
            BigDecimal value;
            if ("UNMAPPED".equals(def.key())) {
                // 这一行存的是「对利润的贡献」：收入类 贷−借 为正、费用类 贷−借 为负，
                // 统一用「贷 − 借」就不必按 category 分符号，也不会把费用当成增加利润
                value = BigDecimal.ZERO;
                for (String code : unmappedCodes) {
                    BigDecimal[] arr = sums.get(code);
                    if (arr != null) {
                        value = value.add(arr[1].subtract(arr[0]));
                    }
                }
            } else {
                value = BigDecimal.ZERO;
                for (String code : def.codes()) {
                    BigDecimal[] arr = sums.get(code);
                    if (arr == null) {
                        continue;
                    }
                    value = value.add(INCOME.equals(def.kind())
                            ? arr[1].subtract(arr[0])      // 收入：贷 − 借
                            : arr[0].subtract(arr[1]));    // 费用：借 − 贷
                }
            }
            values.put(def.key(), scale(value));
        }

        BigDecimal operating = BigDecimal.ZERO;
        for (String key : OPERATING_ADD) {
            operating = operating.add(values.getOrDefault(key, BigDecimal.ZERO));
        }
        for (String key : OPERATING_SUB) {
            operating = operating.subtract(values.getOrDefault(key, BigDecimal.ZERO));
        }
        values.put("OPERATING_PROFIT", scale(operating));

        BigDecimal totalProfit = operating
                .add(values.getOrDefault("NON_OP_INCOME", BigDecimal.ZERO))
                .subtract(values.getOrDefault("NON_OP_EXPENSE", BigDecimal.ZERO));
        values.put("TOTAL_PROFIT", scale(totalProfit));

        BigDecimal netProfit = totalProfit.subtract(values.getOrDefault("INCOME_TAX", BigDecimal.ZERO));
        values.put("NET_PROFIT", scale(netProfit));
        return values;
    }

    private ProfitStatementMetrics buildMetrics(Map<String, BigDecimal> cur, Map<String, BigDecimal> ytd) {
        ProfitStatementMetrics m = new ProfitStatementMetrics();
        BigDecimal revenue = cur.getOrDefault("REVENUE", BigDecimal.ZERO);
        BigDecimal revenueYtd = ytd.getOrDefault("REVENUE", BigDecimal.ZERO);
        BigDecimal cost = cur.getOrDefault("COST", BigDecimal.ZERO);
        BigDecimal costYtd = ytd.getOrDefault("COST", BigDecimal.ZERO);
        BigDecimal gross = revenue.subtract(cost);
        BigDecimal grossYtd = revenueYtd.subtract(costYtd);
        m.setRevenue(scale(revenue));
        m.setRevenueYtd(scale(revenueYtd));
        m.setCost(scale(cost));
        m.setCostYtd(scale(costYtd));
        m.setGrossProfit(scale(gross));
        m.setGrossProfitYtd(scale(grossYtd));
        // 分母为 0 返回 null：0 的含义是「有收入但没赚」，null 才是「没有分母」
        m.setGrossMargin(rate(gross, revenue));
        m.setGrossMarginYtd(rate(grossYtd, revenueYtd));
        m.setOperatingProfit(cur.getOrDefault("OPERATING_PROFIT", BigDecimal.ZERO));
        m.setOperatingProfitYtd(ytd.getOrDefault("OPERATING_PROFIT", BigDecimal.ZERO));
        BigDecimal net = cur.getOrDefault("NET_PROFIT", BigDecimal.ZERO);
        BigDecimal netYtd = ytd.getOrDefault("NET_PROFIT", BigDecimal.ZERO);
        m.setNetProfit(scale(net));
        m.setNetProfitYtd(scale(netYtd));
        m.setNetMargin(rate(net, revenue));
        m.setNetMarginYtd(rate(netYtd, revenueYtd));
        return m;
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 某科目按方向折算成「增加利润为正」的金额：
     * 收入类取 贷 − 借，费用类取 借 − 贷；科目缺失（凭证用了未建科目）按收入方向处理并留日志。
     */
    private BigDecimal signedOf(BigDecimal[] arr, String category) {
        if (arr == null) {
            return BigDecimal.ZERO;
        }
        if (EXPENSE.equals(category)) {
            return arr[0].subtract(arr[1]);
        }
        if (category == null) {
            log.warn("利润表：凭证里出现未建科目的编码，按收入方向计入未映射损益");
        }
        return arr[1].subtract(arr[0]);
    }

    private Map<String, FinAccount> loadAccounts() {
        Map<String, FinAccount> map = new LinkedHashMap<>();
        for (FinAccount account : accountMapper.selectList(null)) {
            if (account.getCode() != null) {
                map.putIfAbsent(account.getCode(), account);
            }
        }
        return map;
    }

    private static boolean isZero(BigDecimal[] arr) {
        return arr == null || (arr[0].signum() == 0 && arr[1].signum() == 0);
    }

    private static BigDecimal nullToZero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(4, RoundingMode.HALF_UP);
    }

    private static BigDecimal rate(BigDecimal numerator, BigDecimal denominator) {
        if (denominator == null || denominator.signum() == 0) {
            return null;
        }
        return numerator.multiply(HUNDRED).divide(denominator, 2, RoundingMode.HALF_UP);
    }
}
