package com.yichen.finance.service;

import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.SubjectBalanceRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 资产负债表（M35-A）：期末 / 年初两列，资产 = 负债 + 所有者权益。
 * <p>
 * 取数全部复用 {@link FinanceService#subjectBalance(LocalDate, LocalDate)}（from = null 时即「截至 to 的余额」），
 * 因此期初、IN 分片、不做 join、方向统一这些口径不需要在这里重写一遍。
 * <p>
 * 两条关键口径（改任一条都会让报表不平）：
 * <ol>
 *   <li><b>合计行按「整类科目求和」</b>，不按明细行相加——将来新增科目忘了配行，报表会静默少算且立刻不平；</li>
 *   <li><b>未结转的损益并入「本年利润」行</b>——恒等式里损益本来就在贷方那一侧，不并入则负债+权益少一块。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class BalanceSheetService {

    private final FinanceService financeService;

    private static final String ASSET = "ASSET";
    private static final String LIABILITY = "LIABILITY";
    private static final String EQUITY = "EQUITY";
    private static final String INCOME = "INCOME";
    private static final String EXPENSE = "EXPENSE";

    /** 展示分组（M53 D3）：只影响前端分组标题，不参与金额计算 */
    private static final String CURRENT = "CURRENT";
    private static final String NON_CURRENT = "NON_CURRENT";

    /**
     * 明细行定义（M53：8 行 → 26 行，对齐准则格式）。
     * <p>
     * 新增科目要同步在这里加一行，否则它只会出现在 unmapped 里提示——V60 加了 22 个科目却没改这里的话，
     * 前端会立刻弹出「22 个科目未归集、金额全是 0.00」的黄条，看起来像故障。
     * 这条约束由 {@code ChartOfAccountsTest} 的「种子科目全覆盖」断言守着，不靠人记。
     * <p>
     * subSection 仅作展示分组；金额方向与合计口径一律看 section（见 signed / sumByCategory）。
     */
    private static final List<RowDef> ROWS = List.of(
            // ---- 资产 · 流动资产
            new RowDef(ASSET, CURRENT, "货币资金", List.of("1001", "1002", "1012"), false),
            new RowDef(ASSET, CURRENT, "交易性金融资产", List.of("1101"), false),
            new RowDef(ASSET, CURRENT, "应收票据", List.of("1121"), false),
            // 1231 坏账准备（M142）：应收账款的备抵科目，贷方余额在 subjectBalance 里是负数，与 1122 相加即
            // 应收账款净额——与「存货」行含 1471、「固定资产」行含 1602 完全同款，不写特判。
            // 会计准则要求应收按净额列示；单开一行「减：坏账准备」会让资产合计虚高、还要用户自己做减法。
            new RowDef(ASSET, CURRENT, "应收账款", List.of("1122", "1231"), false),
            new RowDef(ASSET, CURRENT, "预付账款", List.of("1123"), false),
            new RowDef(ASSET, CURRENT, "其他应收款", List.of("1221"), false),
            // 存货含在制品与车间费用：5001/5002/5101 的 category 虽是 EXPENSE（借增），
            // 但它们是成本类（编码 5 开头）不是损益类，余额就是 WIP。用友/金蝶的「存货」同样含「生产成本」余额（M51-B）。
            // 1471 存货跌价准备是备抵科目：贷方余额在 subjectBalance 里是负数，与本行其余科目相加即存货净值，
            // 与「固定资产」行含 1602 完全同款，不需要特判（M73 D11）。会计准则要求存货按净额列示，
            // 单开一行会让资产合计虚高、还要用户自己做减法。
            // 1404 材料成本差异（M104）：采购发票价差，借方余额 = 超支、贷方 = 节约，与 1471 同款直接相加即净值
            new RowDef(ASSET, CURRENT, "存货", List.of("1403", "1404", "1405", "1406", "1408", "5001", "5002", "5101", "1471"), false),
            // ---- 资产 · 非流动资产
            // 固定资产 / 无形资产按净值列示：备抵科目（1602/1702）贷方余额在 subjectBalance 里是负数，
            // 与主体科目相加即净值，不需要为备抵科目写特判（M39 设计 C7）
            new RowDef(ASSET, NON_CURRENT, "固定资产", List.of("1601", "1602"), false),
            new RowDef(ASSET, NON_CURRENT, "在建工程", List.of("1604"), false),
            new RowDef(ASSET, NON_CURRENT, "无形资产", List.of("1701", "1702"), false),
            new RowDef(ASSET, NON_CURRENT, "长期待摊费用", List.of("1801"), false),
            // ---- 负债 · 流动负债
            new RowDef(LIABILITY, CURRENT, "短期借款", List.of("2001"), false),
            new RowDef(LIABILITY, CURRENT, "应付票据", List.of("2201"), false),
            new RowDef(LIABILITY, CURRENT, "应付账款", List.of("2202"), false),
            new RowDef(LIABILITY, CURRENT, "预收账款", List.of("2203"), false),
            new RowDef(LIABILITY, CURRENT, "应付职工薪酬", List.of("2211"), false),
            // 2221 是父级（不直接记账），增值税进项/销项记在 2221-01 / 2221-02、附加税费记在
            // 2221-03/04/05、月末结转后的未交增值税记在 2221-06、企业所得税记在 2221-07
            // （M144 / M148 / M149 / M150）——行定义按精确
            // code 聚合，子科目不列进来这条余额会从资负表消失，导致表不平（坑 66 同源）
            new RowDef(LIABILITY, CURRENT, "应交税费",
                    List.of("2221", "2221-01", "2221-02", "2221-03", "2221-04", "2221-05", "2221-06",
                            "2221-07"), false),
            new RowDef(LIABILITY, CURRENT, "其他应付款", List.of("2241"), false),
            // ---- 负债 · 非流动负债
            new RowDef(LIABILITY, NON_CURRENT, "长期借款", List.of("2501"), false),
            // 2401 递延收益按非流动列示：准则要求按「一年内转入损益」拆分，扁平科目做不到，
            // 取保守口径（补助多与资产相关、分期转入）。别当成 bug 改成流动（M53 Q9）
            new RowDef(LIABILITY, NON_CURRENT, "递延收益", List.of("2401"), false),
            // ---- 所有者权益
            new RowDef(EQUITY, EQUITY, "实收资本", List.of("4001"), false),
            new RowDef(EQUITY, EQUITY, "资本公积", List.of("4002"), false),
            new RowDef(EQUITY, EQUITY, "盈余公积", List.of("4101"), false),
            // 4103 + 全部损益类（未结转时损益还挂在 6001/6401 上；判据是编码 6 开头，见 isProfitAndLoss）
            new RowDef(EQUITY, EQUITY, "本年利润", List.of("4103"), true),
            new RowDef(EQUITY, EQUITY, "未分配利润", List.of("4104"), false)
    );

    /** 报表行定义。subSection 只是展示分组，不参与计算。 */
    private record RowDef(String section, String subSection, String name, List<String> codes,
                          boolean withProfitAndLoss) {
    }

    public BalanceSheetView build(LocalDate date) {
        LocalDate asOf = date == null ? LocalDate.now() : date;
        LocalDate beginDate = asOf.withDayOfYear(1).minusDays(1);
        Map<String, SubjectBalanceRow> endMap = balanceMap(asOf);
        Map<String, SubjectBalanceRow> beginMap = balanceMap(beginDate);

        BalanceSheetView view = new BalanceSheetView();
        view.setDate(asOf);
        view.setBeginDate(beginDate);

        List<BalanceSheetRow> rows = new ArrayList<>();
        for (String section : List.of(ASSET, LIABILITY, EQUITY)) {
            for (String sub : subSectionsOf(section)) {
                BigDecimal subEnd = BigDecimal.ZERO;
                BigDecimal subBegin = BigDecimal.ZERO;
                int detail = 0;
                for (RowDef def : ROWS) {
                    if (!def.section().equals(section) || !def.subSection().equals(sub)) {
                        continue;
                    }
                    BigDecimal end = lineAmount(def, endMap, section);
                    BigDecimal begin = lineAmount(def, beginMap, section);
                    rows.add(line(section, sub, 2, def.name(), String.join(",", def.codes()),
                            end, begin, false, false));
                    subEnd = subEnd.add(end);
                    subBegin = subBegin.add(begin);
                    detail++;
                }
                // 小计行（M53 D7）：由本组明细行相加，不交给前端——否则展示口径与汇总口径会错位（坑 41）。
                // 权益段只有一个分组，小计与总计同名，不单独出一行。
                if (detail > 0 && !EQUITY.equals(section)) {
                    rows.add(line(section, sub, 1, subSummaryName(section, sub), "",
                            subEnd, subBegin, true, false));
                }
            }
            rows.add(total(section, totalName(section), sumByCategory(endMap, section), sumByCategory(beginMap, section)));
        }

        BigDecimal totalAssets = sumByCategory(endMap, ASSET);
        BigDecimal totalLiabilities = sumByCategory(endMap, LIABILITY);
        BigDecimal totalEquity = sumByCategory(endMap, EQUITY);
        BigDecimal beginAssets = sumByCategory(beginMap, ASSET);
        BigDecimal beginLiabilities = sumByCategory(beginMap, LIABILITY);
        BigDecimal beginEquity = sumByCategory(beginMap, EQUITY);

        // 负债和所有者权益合计（右栏最后一行）
        rows.add(line(EQUITY, null, 1, "负债和所有者权益合计", "",
                totalLiabilities.add(totalEquity), beginLiabilities.add(beginEquity), false, true));

        view.setRows(rows);
        view.setTotalAssets(scale(totalAssets));
        view.setTotalLiabilities(scale(totalLiabilities));
        view.setTotalEquity(scale(totalEquity));
        view.setTotalLiabEquity(scale(totalLiabilities.add(totalEquity)));
        BigDecimal diff = scale(totalAssets.subtract(totalLiabilities).subtract(totalEquity));
        view.setDiff(diff);
        view.setBalanced(diff.compareTo(BigDecimal.ZERO) == 0);
        view.setUnmapped(unmapped(endMap, beginMap));
        return view;
    }

    private Map<String, SubjectBalanceRow> balanceMap(LocalDate asOf) {
        Map<String, SubjectBalanceRow> map = new LinkedHashMap<>();
        for (SubjectBalanceRow row : financeService.subjectBalance(null, asOf)) {
            map.put(row.getSubjectCode(), row);
        }
        return map;
    }

    /**
     * 一行（明细）的金额：把该行覆盖的科目余额按「报表段方向」相加。
     * ASSET 取借方净额，LIABILITY / EQUITY 取贷方净额（损益并入本年利润时也折成贷方净额）。
     */
    private BigDecimal lineAmount(RowDef def, Map<String, SubjectBalanceRow> map, String section) {
        BigDecimal sum = BigDecimal.ZERO;
        for (String code : def.codes()) {
            SubjectBalanceRow row = map.get(code);
            if (row != null) {
                sum = sum.add(signed(row, section));
            }
        }
        if (def.withProfitAndLoss()) {
            for (SubjectBalanceRow row : map.values()) {
                if (isProfitAndLoss(row.getSubjectCode())) {
                    sum = sum.add(signed(row, EQUITY));
                }
            }
        }
        return scale(sum);
    }

    /**
     * 合计行的金额：该类**所有**科目求和（含未被任何明细行覆盖的科目）。
     * 这是保证「资产 = 负债 + 权益」恒等的关键——明细行可以漏配，合计不能漏算。
     */
    private BigDecimal sumByCategory(Map<String, SubjectBalanceRow> map, String section) {
        BigDecimal sum = BigDecimal.ZERO;
        for (SubjectBalanceRow row : map.values()) {
            String category = row.getCategory();
            if (section.equals(category)) {
                sum = sum.add(signed(row, section));
            } else if (ASSET.equals(section) && isCostSubject(row.getSubjectCode())) {
                // 成本类科目（5001/5002）余额列在资产端「存货」，合计行必须同口径加上，否则明细合计 ≠ 分类合计
                sum = sum.add(signed(row, section));
            } else if (EQUITY.equals(section) && isProfitAndLoss(row.getSubjectCode())) {
                // 未结转损益并入所有者权益（本年利润行）
                sum = sum.add(signed(row, EQUITY));
            }
        }
        return scale(sum);
    }

    /** 把某科目余额折成报表段方向的正数（ASSET 借净，其余贷净） */
    private BigDecimal signed(SubjectBalanceRow row, String section) {
        BigDecimal balance = row.getBalance() == null ? BigDecimal.ZERO : row.getBalance();
        // subjectBalance 的 balance 已按 debitSide(ASSET/EXPENSE) 给方向
        boolean debitSideSubject = ASSET.equals(row.getCategory()) || EXPENSE.equals(row.getCategory());
        if (ASSET.equals(section)) {
            return debitSideSubject ? balance : balance.negate();
        }
        return debitSideSubject ? balance.negate() : balance;
    }

    /**
     * 是否损益类科目：判据是<b>编码 6 开头</b>，不是 category。
     * <p>5001 生产成本 / 5002 生产成本差异 的 category 也是 EXPENSE（借增方向），但它们属于成本类（在制品，列在存货），
     * 混进「本年利润」会让资产端（存货只列 1405）与权益端差出整个在制品余额——报表不平（M41 引入 5001 余额后才有这个隐患）。
     */
    /** 成本类科目（5 开头）：在制品，报表上列作存货，方向同资产 */
    private boolean isCostSubject(String subjectCode) {
        return subjectCode != null && subjectCode.startsWith("5");
    }

    private boolean isProfitAndLoss(String subjectCode) {
        return subjectCode != null && subjectCode.startsWith("6");
    }

    private List<BalanceSheetView.UnmappedRow> unmapped(Map<String, SubjectBalanceRow> endMap,
                                                        Map<String, SubjectBalanceRow> beginMap) {
        Set<String> covered = new TreeSet<>();
        for (RowDef def : ROWS) {
            covered.addAll(def.codes());
        }
        Set<String> codes = new TreeSet<>(endMap.keySet());
        codes.addAll(beginMap.keySet());
        List<BalanceSheetView.UnmappedRow> list = new ArrayList<>();
        for (String code : codes) {
            if (covered.contains(code)) {
                continue;
            }
            SubjectBalanceRow endRow = endMap.get(code);
            SubjectBalanceRow beginRow = beginMap.get(code);
            String category = endRow != null ? endRow.getCategory() : beginRow.getCategory();
            // 损益类是被「本年利润」行显式并入的，不算漏归集
            if (isProfitAndLoss(endRow != null ? endRow.getSubjectCode() : beginRow.getSubjectCode())) {
                continue;
            }
            BalanceSheetView.UnmappedRow row = new BalanceSheetView.UnmappedRow();
            row.setCode(code);
            row.setName(endRow != null ? endRow.getSubjectName() : beginRow.getSubjectName());
            row.setCategory(category);
            row.setEndAmount(scale(endRow == null ? BigDecimal.ZERO : nullToZero(endRow.getBalance())));
            row.setBeginAmount(scale(beginRow == null ? BigDecimal.ZERO : nullToZero(beginRow.getBalance())));
            list.add(row);
        }
        return list;
    }

    /**
     * 某段内的展示分组顺序（M53 D3）。
     * 权益段只有一组，因此不生成小计行——小计与总计同名会让报表出现两行「所有者权益合计」。
     */
    private List<String> subSectionsOf(String section) {
        return switch (section) {
            case ASSET, LIABILITY -> List.of(CURRENT, NON_CURRENT);
            default -> List.of(EQUITY);
        };
    }

    private String subSummaryName(String section, String subSection) {
        if (ASSET.equals(section)) {
            return CURRENT.equals(subSection) ? "流动资产合计" : "非流动资产合计";
        }
        return CURRENT.equals(subSection) ? "流动负债合计" : "非流动负债合计";
    }

    private String totalName(String section) {
        return switch (section) {
            case ASSET -> "资产合计";
            case LIABILITY -> "负债合计";
            default -> "所有者权益合计";
        };
    }

    private BalanceSheetRow line(String section, String subSection, int level, String name, String codes,
                                 BigDecimal end, BigDecimal begin, boolean summary, boolean total) {
        BalanceSheetRow row = new BalanceSheetRow();
        row.setSection(section);
        row.setSubSection(subSection);
        row.setLevel(level);
        row.setName(name);
        row.setCodes(codes);
        row.setEndAmount(scale(end));
        row.setBeginAmount(scale(begin));
        row.setSummary(summary);
        row.setTotal(total);
        return row;
    }

    private BalanceSheetRow total(String section, String name, BigDecimal end, BigDecimal begin) {
        return line(section, null, 1, name, "", end, begin, false, true);
    }

    private BigDecimal nullToZero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private BigDecimal scale(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(4, RoundingMode.HALF_UP);
    }
}
