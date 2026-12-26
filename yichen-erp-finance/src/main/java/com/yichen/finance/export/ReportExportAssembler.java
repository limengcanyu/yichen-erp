package com.yichen.finance.export;

import com.yichen.common.excel.ExportColumn;
import com.yichen.common.excel.ExportRow;
import com.yichen.common.excel.ExportSheet;
import com.yichen.finance.dto.AgingPartnerRow;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.CashFlowIndirect;
import com.yichen.finance.dto.CashFlowIndirectRow;
import com.yichen.finance.dto.CashFlowRow;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.GeneralLedgerMonthView;
import com.yichen.finance.dto.GeneralLedgerView;
import com.yichen.finance.dto.LedgerRowView;
import com.yichen.finance.dto.LedgerView;
import com.yichen.finance.dto.ProfitStatementMetrics;
import com.yichen.finance.dto.ProfitStatementRow;
import com.yichen.finance.dto.ProfitStatementView;
import com.yichen.finance.dto.SubjectChange;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 财务报表 DTO → {@link ExportSheet} 的组装（M92）。
 *
 * <p>纪律：<b>只做排版，不算口径</b>。所有金额一律从 Service 已经算好的 View 里取，
 * 组装器里<b>不允许</b>出现「sum / 加减 / 重新筛选」这类逻辑——否则导出会变成第二份口径
 * （「页面一个数、导出另一个数」是最难查的那类问题）。
 *
 * <p>唯一允许的加工是「展示形态」：缩进、分组标题、把 {@code null} 留成空白、给校验不平的行标红。
 */
public final class ReportExportAssembler {

    private static final List<ExportColumn> BALANCE_COLUMNS = List.of(
            ExportColumn.text("项目", 44),
            ExportColumn.money("期末余额", 18),
            ExportColumn.money("年初余额", 18));

    private static final List<ExportColumn> PROFIT_COLUMNS = List.of(
            ExportColumn.text("项目", 44),
            ExportColumn.money("本期金额", 18),
            ExportColumn.money("本年累计", 18));

    private static final List<ExportColumn> CASH_COLUMNS = List.of(
            ExportColumn.text("项目", 46),
            ExportColumn.money("金额", 18));

    /** 与 Ledger.vue 的明细账表头同词同序（业务类型/业务单号单列，别塞进摘要括号里） */
    private static final List<ExportColumn> LEDGER_COLUMNS = List.of(
            ExportColumn.date("日期", 12),
            ExportColumn.text("凭证号", 18),
            ExportColumn.text("业务类型", 14),
            ExportColumn.text("业务单号", 20),
            ExportColumn.text("摘要", 30),
            ExportColumn.text("科目", 18),
            ExportColumn.money("借方", 16),
            ExportColumn.money("贷方", 16),
            ExportColumn.text("方向", 6),
            ExportColumn.money("余额", 16));

    /** 与 Ledger.vue 的总账表头同词：「月初/月末余额」「凭证张数」，不另造叫法 */
    private static final List<ExportColumn> GENERAL_LEDGER_COLUMNS = List.of(
            ExportColumn.text("月份", 12),
            ExportColumn.money("月初余额", 16),
            ExportColumn.money("本期借方", 16),
            ExportColumn.money("本期贷方", 16),
            ExportColumn.money("月末余额", 16),
            ExportColumn.text("方向", 6),
            ExportColumn.integer("凭证张数", 10));

    private static final List<ExportColumn> AGING_COLUMNS = List.of(
            ExportColumn.text("往来单位编码", 14),
            ExportColumn.text("往来单位", 26),
            ExportColumn.money("0-30 天", 14),
            ExportColumn.money("31-60 天", 14),
            ExportColumn.money("61-90 天", 14),
            ExportColumn.money("90 天以上", 14),
            ExportColumn.money("未结合计", 16),
            ExportColumn.money("其中逾期", 14),
            ExportColumn.integer("最长逾期", 10),
            ExportColumn.integer("单据数", 9));

    private ReportExportAssembler() {
    }

    // ------------------------------------------------------------------ 资产负债表

    public static ExportSheet balanceSheet(BalanceSheetView view) {
        List<ExportRow> rows = new ArrayList<>();
        String lastSection = null;
        for (BalanceSheetRow row : view.getRows()) {
            if (!row.getSection().equals(lastSection)) {
                rows.add(ExportRow.group(sectionTitle(row.getSection())));
                lastSection = row.getSection();
            }
            rows.add(rowOf(row));
        }
        List<ExportRow> footers = new ArrayList<>();
        footers.add(ExportRow.bold("资产合计", view.getTotalAssets(), null));
        footers.add(checkLine(view.getBalanced(), "资产合计 " + money(view.getTotalAssets())
                + " = 负债与所有者权益合计 " + money(view.getTotalLiabEquity())
                + "（差额 " + money(view.getDiff()) + "）", view.getDiff()));
        List<String> notes = new ArrayList<>();
        notes.add("截止日 " + view.getDate() + "，年初 " + view.getBeginDate());
        if (!view.getUnmapped().isEmpty()) {
            notes.add("有 " + view.getUnmapped().size() + " 个科目未映射到报表行，合计未计入本表（详见页面「未映射科目」）");
        }
        return ExportSheet.of("资产负债表", "资产负债表", notes, BALANCE_COLUMNS, rows, footers);
    }

    private static String sectionTitle(String section) {
        return switch (section) {
            case "ASSET" -> "一、资产";
            case "LIABILITY" -> "二、负债";
            case "EQUITY" -> "三、所有者权益";
            default -> section;
        };
    }

    private static ExportRow rowOf(BalanceSheetRow row) {
        String name = indent(row.getLevel()) + row.getName();
        if (Boolean.TRUE.equals(row.getTotal()) || Boolean.TRUE.equals(row.getSummary())) {
            return ExportRow.bold(name, row.getEndAmount(), row.getBeginAmount());
        }
        return ExportRow.of(name, row.getEndAmount(), row.getBeginAmount());
    }

    // ------------------------------------------------------------------ 利润表

    public static ExportSheet profitStatement(ProfitStatementView view) {
        List<ExportRow> rows = new ArrayList<>();
        for (ProfitStatementRow row : view.getRows()) {
            String name = indent(row.getLevel()) + row.getName();
            if (row.isSubtotal()) {
                rows.add(ExportRow.bold(name, row.getCurrent(), row.getYtd()));
            } else {
                rows.add(ExportRow.of(name, row.getCurrent(), row.getYtd()));
            }
        }
        ProfitStatementMetrics m = view.getMetrics();
        List<ExportRow> footers = new ArrayList<>();
        footers.add(ExportRow.bold("营业收入（管理口径）", m.getRevenue(), m.getRevenueYtd()));
        footers.add(ExportRow.bold("营业成本（管理口径）", m.getCost(), m.getCostYtd()));
        footers.add(ExportRow.bold("毛利", m.getGrossProfit(), m.getGrossProfitYtd()));

        List<String> notes = new ArrayList<>();
        notes.add("期间 " + view.getFrom() + " ~ " + view.getTo() + "，本年累计自 " + view.getYearStart());
        notes.add("本表按凭证发生额统计，不含期间结转凭证（PERIOD_CLOSING），因此永远反映真实损益");
        if (!view.getUnmapped().isEmpty()) {
            notes.add("有 " + view.getUnmapped().size() + " 个损益科目未映射到报表行，已按「贷 − 借」计入利润");
        }
        return ExportSheet.of("利润表", "利润表", notes, PROFIT_COLUMNS, rows, footers);
    }

    // ------------------------------------------------------------------ 现金流量表（两个 sheet）

    public static List<ExportSheet> cashFlow(CashFlowView view) {
        return List.of(cashFlowMain(view), cashFlowIndirect(view));
    }

    private static ExportSheet cashFlowMain(CashFlowView view) {
        List<ExportRow> rows = new ArrayList<>();
        if (view.getSections() != null) {
            for (CashFlowSection section : view.getSections()) {
                rows.add(ExportRow.group(section.getCategoryName()));
                for (CashFlowRow row : section.getRows()) {
                    rows.add(ExportRow.of("    " + row.getItem(), row.getAmount()));
                }
                rows.add(ExportRow.bold("小计：" + section.getCategoryName(), section.getNet()));
            }
        }
        List<ExportRow> footers = new ArrayList<>();
        footers.add(ExportRow.bold("现金及现金等价物净增加额", view.getNetIncrease()));
        footers.add(ExportRow.of("加：期初现金及现金等价物余额", view.getOpeningCash()));
        footers.add(ExportRow.bold("期末现金及现金等价物余额", view.getClosingCash()));
        footers.add(checkLine(view.getBalanced(),
                "期初 " + money(view.getOpeningCash()) + " + 净增加 " + money(view.getNetIncrease())
                        + " = 期末 " + money(view.getClosingCash()) + "（差额 " + money(view.getDiff()) + "）",
                view.getDiff()));

        List<String> notes = new ArrayList<>();
        notes.add("期间 " + view.getFrom() + " ~ " + view.getTo() + "，直接法");
        return ExportSheet.of("现金流量表", "现金流量表", notes, CASH_COLUMNS, rows, footers);
    }

    private static ExportSheet cashFlowIndirect(CashFlowView view) {
        CashFlowIndirect indirect = view.getIndirect();
        List<ExportRow> rows = new ArrayList<>();
        if (indirect != null && indirect.getRows() != null) {
            rows.add(ExportRow.group("将净利润调节为经营活动现金流量"));
            for (CashFlowIndirectRow row : indirect.getRows()) {
                String name = indent(row.getLevel()) + row.getName();
                if (Boolean.TRUE.equals(row.getSubtotal())) {
                    rows.add(ExportRow.bold(name, row.getAmount()));
                } else {
                    rows.add(ExportRow.of(name, row.getAmount()));
                }
            }
            if (indirect.getOtherDetail() != null && !indirect.getOtherDetail().isEmpty()) {
                rows.add(ExportRow.group("「其他」的明细"));
                for (SubjectChange change : indirect.getOtherDetail()) {
                    rows.add(ExportRow.of("    " + change.getSubjectCode() + " " + change.getSubjectName(),
                            change.getAmount()));
                }
            }
        }
        List<ExportRow> footers = new ArrayList<>();
        if (indirect != null) {
            footers.add(checkLine(indirect.getReconciled(),
                    "间接法经营净额 " + money(indirect.getOperatingNet()) + " = 直接法 "
                            + money(indirect.getDirectOperatingNet()) + "（差额 " + money(indirect.getDiff()) + "）",
                    indirect.getDiff()));
            footers.add(ExportRow.of("提示：差额不为 0 不代表 bug，通常是往来科目混用、新科目未进盘点清单、"
                    + "或现金科目 is_cash 未配"));
        }
        List<String> notes = new ArrayList<>();
        notes.add("期间 " + view.getFrom() + " ~ " + view.getTo() + "，间接法（补充资料）");
        return ExportSheet.of("补充资料", "现金流量表补充资料（间接法）", notes, CASH_COLUMNS, rows, footers);
    }

    // ------------------------------------------------------------------ 明细账

    public static ExportSheet ledger(LedgerView view) {
        List<ExportRow> rows = new ArrayList<>();
        // 期初行：日期/凭证号留空，摘要写「期初余额」，方向 + 金额对齐会计习惯
        rows.add(ExportRow.bold(null, null, null, null, "期初余额", view.getSubjectCode(),
                null, null, view.getOpeningDirection(), view.getOpeningBalance()));
        for (LedgerRowView row : view.getRows()) {
            rows.add(ExportRow.of(row.getVoucherDate(), row.getDocNo(),
                    row.getBizTypeName(), row.getBizNo(), row.getSummary(),
                    row.getSubjectCode() == null ? view.getSubjectCode() : row.getSubjectCode(),
                    row.getDebitAmount(), row.getCreditAmount(), row.getDirection(), row.getBalance()));
        }
        List<ExportRow> footers = new ArrayList<>();
        footers.add(ExportRow.bold(null, null, null, null, "本期合计", null,
                view.getPeriodDebit(), view.getPeriodCredit(), null, null));
        footers.add(ExportRow.bold(null, null, null, null, "本年累计", null,
                view.getYearDebit(), view.getYearCredit(), null, null));
        footers.add(ExportRow.bold(null, null, null, null, "期末余额", null,
                null, null, view.getClosingDirection(), view.getClosingBalance()));

        List<String> notes = new ArrayList<>();
        notes.add("科目 " + view.getSubjectCode() + " " + view.getSubjectName()
                + (Boolean.TRUE.equals(view.getIncludeChildren()) ? "（含下级 " + view.getChildCodes().size() + " 个）" : ""));
        notes.add("期间 " + view.getYearFrom() + " ~ " + view.getYearTo() + "，共 " + view.getTotalRows() + " 笔");
        if (view.getFutureCount() != null && view.getFutureCount() > 0) {
            notes.add("截止日之后还有 " + view.getFutureCount() + " 张凭证未计入本表（借方 "
                    + money(view.getFutureDebit()) + " / 贷方 " + money(view.getFutureCredit()) + "）");
        }
        return ExportSheet.of("明细账", "科目明细账", notes, LEDGER_COLUMNS, rows, footers);
    }

    // ------------------------------------------------------------------ 总账

    public static ExportSheet generalLedger(GeneralLedgerView view) {
        List<ExportRow> rows = new ArrayList<>();
        for (GeneralLedgerMonthView month : view.getMonths()) {
            String label = month.getMonth() + (Boolean.TRUE.equals(month.getPartial()) ? "（未结）" : "");
            rows.add(ExportRow.of(label, month.getOpeningBalance(), month.getDebit(), month.getCredit(),
                    month.getClosingBalance(), month.getClosingDirection(), month.getVoucherCount()));
        }
        List<ExportRow> footers = new ArrayList<>();
        footers.add(ExportRow.bold("合计", null, view.getTotalDebit(), view.getTotalCredit(),
                view.getClosingBalance(), view.getClosingDirection(), null));

        List<String> notes = new ArrayList<>();
        notes.add("科目 " + view.getSubjectCode() + " " + view.getSubjectName()
                + (Boolean.TRUE.equals(view.getIncludeChildren()) ? "（含下级 " + view.getChildCodes().size() + " 个）" : ""));
        notes.add("期间 " + view.getFrom() + " ~ " + view.getTo() + "，每个自然月一行（无发生额也列出），"
                + "未结账的月份在月份后标「（未结）」");
        if (view.getFutureCount() != null && view.getFutureCount() > 0) {
            notes.add("截止日之后还有 " + view.getFutureCount() + " 张凭证未计入");
        }
        return ExportSheet.of("总账", "科目总账", notes, GENERAL_LEDGER_COLUMNS, rows, footers);
    }

    // ------------------------------------------------------------------ 账龄

    public static ExportSheet aging(AgingSummary summary) {
        List<ExportRow> rows = new ArrayList<>();
        for (AgingPartnerRow row : summary.getRows()) {
            rows.add(ExportRow.of(row.getPartnerCode(), row.getPartnerName(),
                    row.getBucket0To30(), row.getBucket31To60(), row.getBucket61To90(), row.getBucketOver90(),
                    row.getOutstanding(), row.getOverdueAmount(), row.getMaxOverdueDays(), row.getOpenCount()));
        }
        List<ExportRow> footers = new ArrayList<>();
        if (summary.getTotal() != null) {
            footers.add(ExportRow.bold("合计（" + summary.getTotal().getPartnerCount() + " 个往来单位）", null,
                    summary.getTotal().getBucket0To30(), summary.getTotal().getBucket31To60(),
                    summary.getTotal().getBucket61To90(), summary.getTotal().getBucketOver90(),
                    summary.getTotal().getOutstanding(), summary.getTotal().getOverdueAmount(),
                    null, summary.getTotal().getOpenCount()));
        }

        List<String> notes = new ArrayList<>();
        notes.add((summary.getType() == null ? "RECEIVABLE" : summary.getType())
                + " / 截止 " + summary.getAsOf() + " / 口径 " + summary.getBasis());
        notes.add("合计是当前筛选结果的合计（被筛掉的行不计入），与页面一致");
        if (!summary.getRows().isEmpty()) {
            notes.add("共 " + summary.getRows().size() + " 个往来单位");
        }
        return ExportSheet.of("账龄", (summary.getType() == null ? "应收" : "应付") + "账龄表",
                notes, AGING_COLUMNS, rows, footers);
    }

    // ------------------------------------------------------------------ 工具

    private static String indent(Integer level) {
        if (level == null || level <= 1) {
            return "";
        }
        return "    ".repeat(level - 1);
    }

    private static String money(BigDecimal amount) {
        return amount == null ? "-" : amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /** 校验行：平了写「校验通过」，不平写具体差额并整行标红。 */
    private static ExportRow checkLine(Boolean ok, String text, BigDecimal diff) {
        boolean passed = Boolean.TRUE.equals(ok) || (diff != null && diff.abs().compareTo(new BigDecimal("0.01")) < 0);
        if (passed) {
            return ExportRow.of("校验：" + text + " —— 校验通过");
        }
        return ExportRow.danger("校验：" + text + " —— 不平衡，请先核对");
    }
}
