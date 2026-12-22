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

    /**
     * 明细行定义：新增科目要同步在这里加一行，否则它只会出现在 unmapped 里提示。
     * 与 ApprovalSupport 的 biz_type → 权限码映射同一性质——改动要两处同步。
     */
    private static final List<RowDef> ROWS = List.of(
            new RowDef(ASSET, "货币资金", List.of("1001", "1002"), false),
            new RowDef(ASSET, "应收账款", List.of("1122"), false),
            // 存货含在制品：5001 生产成本 / 5002 生产成本差异 的 category 虽是 EXPENSE（借增），
            // 但它们是成本类（编码 5 开头）不是损益类，余额就是 WIP。用友/金蝶的「存货」同样含「生产成本」科目余额（M51-B）。
            new RowDef(ASSET, "存货", List.of("1405", "5001", "5002"), false),
            // 固定资产按净值列示：1601 借方 + 1602 贷方（ASSET 类贷方余额在 subjectBalance 里是负数），
            // 相加即净值，不需要为备抵科目写任何特判（M39 设计 C7）
            new RowDef(ASSET, "固定资产", List.of("1601", "1602"), false),
            new RowDef(LIABILITY, "应付账款", List.of("2202"), false),
            new RowDef(EQUITY, "实收资本", List.of("4001"), false),
            // 4103 + 全部损益类（未结转时损益还挂在 6001/6401 上；判据是编码 6 开头，见 isProfitAndLoss）
            new RowDef(EQUITY, "本年利润", List.of("4103"), true),
            new RowDef(EQUITY, "未分配利润", List.of("4104"), false)
    );

    /** 报表行定义 */
    private record RowDef(String section, String name, List<String> codes, boolean withProfitAndLoss) {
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
            for (RowDef def : ROWS) {
                if (!def.section().equals(section)) {
                    continue;
                }
                BigDecimal end = lineAmount(def, endMap, section);
                BigDecimal begin = lineAmount(def, beginMap, section);
                rows.add(line(section, 2, def.name(), String.join(",", def.codes()), end, begin, false));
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
        rows.add(line(EQUITY, 1, "负债和所有者权益合计", "",
                totalLiabilities.add(totalEquity), beginLiabilities.add(beginEquity), true));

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

    private String totalName(String section) {
        return switch (section) {
            case ASSET -> "资产合计";
            case LIABILITY -> "负债合计";
            default -> "所有者权益合计";
        };
    }

    private BalanceSheetRow line(String section, int level, String name, String codes,
                                 BigDecimal end, BigDecimal begin, boolean total) {
        BalanceSheetRow row = new BalanceSheetRow();
        row.setSection(section);
        row.setLevel(level);
        row.setName(name);
        row.setCodes(codes);
        row.setEndAmount(scale(end));
        row.setBeginAmount(scale(begin));
        row.setSummary(false);
        row.setTotal(total);
        return row;
    }

    private BalanceSheetRow total(String section, String name, BigDecimal end, BigDecimal begin) {
        return line(section, 1, name, "", end, begin, true);
    }

    private BigDecimal nullToZero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private BigDecimal scale(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(4, RoundingMode.HALF_UP);
    }
}
