package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.dto.AgingPartnerRow;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.AgingTotal;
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
import com.yichen.finance.export.ExcelExporter;
import com.yichen.finance.export.ExcelResponse;
import com.yichen.finance.export.ExportRow;
import com.yichen.finance.export.ExportSheet;
import com.yichen.finance.export.ReportExportAssembler;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M92 财务报表导出的测试（15 例）。
 *
 * <p>为什么不起 Spring 上下文：导出链路的两个环节（组装器 + 内核）都是纯函数，
 * 真正需要真库的是「数字对不对」，那部分由真机验收 + 既有报表测试覆盖。
 * 这里锁的是<b>排版契约</b>（列名/列序/加粗/红字/合并/sheet 名）与<b>端点契约</b>（路径 + 权限码）。
 */
@DisplayName("M92 报表导出：组装器排版 + 端点契约")
class ReportExportTest {

    // ------------------------------------------------------------------ 资负表

    @Test
    @DisplayName("T1 资负表：三段分组标题、合计行加粗、校验行写「校验通过」")
    void balanceSheetStructure() throws Exception {
        BalanceSheetView view = new BalanceSheetView();
        view.setDate(LocalDate.of(2026, 12, 26));
        view.setBeginDate(LocalDate.of(2026, 1, 1));
        view.setRows(List.of(
                balanceRow("ASSET", "CURRENT", 1, "流动资产合计", "1100.00", "1000.00", true, false),
                balanceRow("ASSET", "CURRENT", 2, "货币资金", "1100.00", "1000.00", false, false),
                balanceRow("ASSET", null, 1, "资产合计", "1100.00", "1000.00", false, true),
                balanceRow("LIABILITY", "CURRENT", 1, "流动负债合计", "600.00", "500.00", true, false),
                balanceRow("LIABILITY", null, 1, "负债合计", "600.00", "500.00", false, true),
                balanceRow("EQUITY", null, 1, "所有者权益合计", "500.00", "500.00", false, true)));
        view.setUnmapped(List.of());
        view.setTotalAssets(new BigDecimal("1100.00"));
        view.setTotalLiabEquity(new BigDecimal("1100.00"));
        view.setDiff(BigDecimal.ZERO);
        view.setBalanced(true);

        ExportSheet sheet = ReportExportAssembler.balanceSheet(view);
        assertEquals(List.of("项目", "期末余额", "年初余额"),
                sheet.getColumns().stream().map(c -> c.header()).toList());
        assertEquals("资产负债表", sheet.getName());

        Sheet s = firstSheet(ExcelExporter.write(sheet));
        List<String> colA = columnText(s, 0);
        assertTrue(colA.contains("一、资产"), "缺资产分组标题：" + colA);
        assertTrue(colA.contains("二、负债"), "缺负债分组标题：" + colA);
        assertTrue(colA.contains("三、所有者权益"), "缺权益分组标题：" + colA);
        assertTrue(colA.contains("    货币资金"), "二级行应缩进 4 空格：" + colA);
        assertFalse(colA.contains("资产合计 "), "校验行不该出现在项目列里");

        Row totalRow = rowByName(s, "资产合计");
        assertNotNull(totalRow, "缺「资产合计」行");
        assertTrue(bold(totalRow.getCell(0)), "合计行应加粗");
        assertEquals(1100.0, totalRow.getCell(1).getNumericCellValue(), 1e-9);
        assertTrue(anyCellContains(s, "校验通过"), "缺校验通过行");
    }

    @Test
    @DisplayName("T2 资负表：不平的校验行标红并把差额写出来")
    void balanceSheetUnbalancedIsRed() throws Exception {
        BalanceSheetView view = minimalBalanceSheet();
        view.setBalanced(false);
        view.setDiff(new BigDecimal("12.34"));
        Sheet s = firstSheet(ExcelExporter.write(ReportExportAssembler.balanceSheet(view)));
        Row check = rowContaining(s, "不平衡");
        assertNotNull(check, "不平应输出「不平衡」校验行");
        assertEquals(IndexedColors.RED.getIndex(), fontColor(check.getCell(0)),
                "不平的校验行文字应为红色");
        assertTrue(text(check.getCell(0)).contains("12.34"), "应写出差额：" + text(check.getCell(0)));
    }

    @Test
    @DisplayName("T3 资负表：有未映射科目时在说明区提示条数")
    void balanceSheetUnmappedNote() {
        BalanceSheetView view = minimalBalanceSheet();
        view.setUnmapped(List.of(unmapped("9999"), unmapped("8888")));
        ExportSheet sheet = ReportExportAssembler.balanceSheet(view);
        assertTrue(sheet.getNotes().stream().anyMatch(n -> n.contains("2 个科目未映射")), sheet.getNotes().toString());
    }

    // ------------------------------------------------------------------ 利润表

    @Test
    @DisplayName("T4 利润表：子项缩进、小计加粗、管理口径三项进合计区")
    void profitStructure() throws Exception {
        ProfitStatementView view = new ProfitStatementView();
        view.setFrom(LocalDate.of(2026, 1, 1));
        view.setTo(LocalDate.of(2026, 12, 26));
        view.setYearStart(LocalDate.of(2026, 1, 1));
        view.setRows(List.of(
                profitRow("REVENUE", "一、营业收入", 1, true, "1000.00", "9000.00"),
                profitRow("REV_MAIN", "主营业务收入", 2, false, "1000.00", "9000.00"),
                profitRow("NET", "五、净利润", 1, true, "200.00", "1800.00")));
        ProfitStatementMetrics m = new ProfitStatementMetrics();
        m.setRevenue(new BigDecimal("1000.00"));
        m.setRevenueYtd(new BigDecimal("9000.00"));
        m.setCost(new BigDecimal("700.00"));
        m.setCostYtd(new BigDecimal("6300.00"));
        m.setGrossProfit(new BigDecimal("300.00"));
        m.setGrossProfitYtd(new BigDecimal("2700.00"));
        view.setMetrics(m);
        view.setUnmapped(List.of());

        ExportSheet sheet = ReportExportAssembler.profitStatement(view);
        assertEquals(List.of("项目", "本期金额", "本年累计"),
                sheet.getColumns().stream().map(c -> c.header()).toList());

        Sheet s = firstSheet(ExcelExporter.write(sheet));
        List<String> colA = columnText(s, 0);
        assertTrue(colA.contains("    主营业务收入"), "二级行应缩进：" + colA);
        assertTrue(bold(rowByName(s, "一、营业收入").getCell(0)), "小计行应加粗");
        assertTrue(anyCellContains(s, "毛利"), "缺「毛利」合计行");
        assertTrue(anyCellContains(s, "不含期间结转凭证"), "说明区应写明不含结转凭证");
    }

    // ------------------------------------------------------------------ 现金流量表

    @Test
    @DisplayName("T5 现金流量表：一个文件两个 sheet，三节分组 + 各节小计 + 校验行")
    void cashFlowTwoSheets() throws Exception {
        CashFlowView view = new CashFlowView();
        view.setFrom(LocalDate.of(2026, 1, 1));
        view.setTo(LocalDate.of(2026, 12, 26));
        view.setSections(List.of(
                section("OPERATING", "一、经营活动产生的现金流量", "953.10",
                        new CashFlowRow("销售商品、提供劳务收到的现金", new BigDecimal("5000.00"))),
                section("INVESTING", "二、投资活动产生的现金流量", "-2000.00",
                        new CashFlowRow("购建固定资产支付的现金", new BigDecimal("-2000.00")))));
        view.setNetIncrease(new BigDecimal("-1046.90"));
        view.setOpeningCash(new BigDecimal("20000.00"));
        view.setClosingCash(new BigDecimal("18953.10"));
        view.setDiff(new BigDecimal("1046.90"));
        view.setBalanced(false);
        view.setUnmapped(List.of());
        view.setIndirect(indirect());

        List<ExportSheet> sheets = ReportExportAssembler.cashFlow(view);
        assertEquals(2, sheets.size());
        assertEquals("现金流量表", sheets.get(0).getName());
        assertEquals("补充资料", sheets.get(1).getName());

        XSSFWorkbook wb = workbook(ExcelExporter.write(sheets.toArray(new ExportSheet[0])));
        assertEquals(2, wb.getNumberOfSheets());
        Sheet main = wb.getSheetAt(0);
        List<String> colA = columnText(main, 0);
        assertTrue(colA.contains("一、经营活动产生的现金流量"), colA.toString());
        assertTrue(colA.contains("小计：一、经营活动产生的现金流量"), colA.toString());
        assertTrue(anyCellContains(main, "现金及现金等价物净增加额"), "缺净增加额行");
        assertTrue(anyCellContains(main, "期末现金及现金等价物余额"), "缺期末现金行");
        assertNotNull(rowContaining(main, "不平衡"), "期初+净增加≠期末应输出不平衡校验行");
    }

    @Test
    @DisplayName("T6 补充资料：间接法「其他」明细逐科目列出，不平则标红")
    void cashFlowIndirectOtherDetail() throws Exception {
        CashFlowView view = new CashFlowView();
        view.setFrom(LocalDate.of(2026, 1, 1));
        view.setTo(LocalDate.of(2026, 12, 26));
        view.setSections(List.of());
        view.setNetIncrease(BigDecimal.ZERO);
        view.setOpeningCash(BigDecimal.ZERO);
        view.setClosingCash(BigDecimal.ZERO);
        view.setDiff(BigDecimal.ZERO);
        view.setBalanced(true);
        view.setUnmapped(List.of());
        CashFlowIndirect ind = indirect();
        ind.setReconciled(false);
        ind.setDiff(new BigDecimal("7.77"));
        SubjectChange c1 = subjectChange("2202", "应付账款", "100.00");
        SubjectChange c2 = subjectChange("1122", "应收账款", "-30.00");
        ind.setOtherDetail(List.of(c1, c2));
        view.setIndirect(ind);

        ExportSheet sheet = ReportExportAssembler.cashFlow(view).get(1);
        Sheet s = firstSheet(ExcelExporter.write(sheet));
        assertTrue(anyCellContains(s, "「其他」的明细"), "缺其他明细分组");
        assertTrue(anyCellContains(s, "2202 应付账款"), "缺 2202 明细行");
        assertTrue(anyCellContains(s, "1122 应收账款"), "缺 1122 明细行");
        Row check = rowContaining(s, "不平衡");
        assertNotNull(check);
        assertEquals(IndexedColors.RED.getIndex(), fontColor(check.getCell(0)));
    }

    // ------------------------------------------------------------------ 明细账 / 总账

    @Test
    @DisplayName("T7 明细账：期初行在最前、逐笔带业务类型与单号、三段合计、未来凭证提示")
    void ledgerStructure() throws Exception {
        LedgerView view = new LedgerView();
        view.setSubjectCode("1405");
        view.setSubjectName("库存商品");
        view.setCategory("ASSET");
        view.setIncludeChildren(false);
        view.setOpeningBalance(new BigDecimal("100.00"));
        view.setOpeningDirection("借");
        LedgerRowView r = new LedgerRowView();
        r.setVoucherDate(LocalDate.of(2026, 12, 20));
        r.setDocNo("PZ20261220-001");
        r.setBizType("PURCHASE_IN");
        r.setBizTypeName("采购入库");
        r.setBizNo("PR20261220-001");
        r.setSummary("采购入库成本");
        r.setDebitAmount(new BigDecimal("50.00"));
        r.setCreditAmount(BigDecimal.ZERO);
        r.setDirection("借");
        r.setBalance(new BigDecimal("150.00"));
        view.setRows(List.of(r));
        view.setPeriodDebit(new BigDecimal("50.00"));
        view.setPeriodCredit(BigDecimal.ZERO);
        view.setYearDebit(new BigDecimal("50.00"));
        view.setYearCredit(BigDecimal.ZERO);
        view.setYearFrom(LocalDate.of(2026, 1, 1));
        view.setYearTo(LocalDate.of(2026, 12, 26));
        view.setClosingBalance(new BigDecimal("150.00"));
        view.setClosingDirection("借");
        view.setFutureCount(2);
        view.setFutureDebit(new BigDecimal("8.00"));
        view.setFutureCredit(BigDecimal.ZERO);
        view.setTotalRows(1);

        ExportSheet sheet = ReportExportAssembler.ledger(view);
        assertEquals(10, sheet.getColumns().size());
        assertEquals("业务类型", sheet.getColumns().get(2).header());
        assertEquals("业务单号", sheet.getColumns().get(3).header());
        Sheet s = firstSheet(ExcelExporter.write(sheet));
        assertTrue(anyCellContains(s, "期初余额"), "缺期初行");
        Row data = rowContaining(s, "PZ20261220-001");
        assertNotNull(data, "缺凭证号行");
        assertEquals(CellType.NUMERIC, data.getCell(0).getCellType(), "日期列必须是数值日期");
        assertEquals("采购入库", text(data.getCell(2)), "业务类型应单列");
        assertEquals("PR20261220-001", text(data.getCell(3)), "业务单号应单列");
        assertEquals("采购入库成本", text(data.getCell(4)), "摘要保持原文");
        assertTrue(anyCellContains(s, "本期合计"));
        assertTrue(anyCellContains(s, "本年累计"));
        assertTrue(anyCellContains(s, "还有 2 张凭证"), "说明区应提示截止日后的凭证");
    }

    @Test
    @DisplayName("T8 总账：月行带「（未结）」标记、合计行汇总借贷")
    void generalLedgerPartial() throws Exception {
        GeneralLedgerView view = new GeneralLedgerView();
        view.setSubjectCode("1405");
        view.setSubjectName("库存商品");
        view.setIncludeChildren(false);
        view.setChildCodes(List.of());
        view.setFrom(LocalDate.of(2026, 11, 1));
        view.setTo(LocalDate.of(2026, 12, 26));
        view.setMonths(List.of(month("2026-11", "100.00", "20.00", "5.00", "115.00", "借", 3, false),
                month("2026-12", "115.00", "35.00", "0.00", "150.00", "借", 2, true)));
        view.setTotalDebit(new BigDecimal("55.00"));
        view.setTotalCredit(new BigDecimal("5.00"));
        view.setClosingBalance(new BigDecimal("150.00"));
        view.setClosingDirection("借");
        view.setFutureCount(0);

        ExportSheet sheet = ReportExportAssembler.generalLedger(view);
        assertEquals(7, sheet.getColumns().size());
        assertEquals(List.of("月份", "月初余额", "本期借方", "本期贷方", "月末余额", "方向", "凭证张数"),
                sheet.getColumns().stream().map(c -> c.header()).toList(), "总账列名要与页面同词");
        Sheet s = firstSheet(ExcelExporter.write(sheet));
        assertTrue(anyCellContains(s, "2026-12（未结）"), "未结月份应带标记");
        assertFalse(anyCellContains(s, "2026-11（未结）"), "已结月份不该带标记");
        Row total = rowContaining(s, "合计");
        assertNotNull(total);
        assertTrue(bold(total.getCell(0)));
        assertEquals(55.0, total.getCell(2).getNumericCellValue(), 1e-9);
    }

    // ------------------------------------------------------------------ 账龄

    @Test
    @DisplayName("T9 账龄：列名与列序逐字对齐页面，合计随筛选")
    void agingMatchesPageColumns() throws Exception {
        AgingSummary summary = new AgingSummary();
        summary.setAsOf(LocalDate.of(2026, 12, 26));
        summary.setBasis("DUE_DATE");
        summary.setType("RECEIVABLE");
        AgingPartnerRow p = new AgingPartnerRow();
        p.setPartnerId(1L);
        p.setPartnerCode("C001");
        p.setPartnerName("鑫达五金厂");
        p.setBucket0To30(new BigDecimal("10.00"));
        p.setBucket31To60(new BigDecimal("20.00"));
        p.setBucket61To90(new BigDecimal("30.00"));
        p.setBucketOver90(new BigDecimal("40.00"));
        p.setOutstanding(new BigDecimal("100.00"));
        p.setOverdueAmount(new BigDecimal("90.00"));
        p.setMaxOverdueDays(120);
        p.setOpenCount(3);
        summary.setRows(List.of(p));
        AgingTotal t = new AgingTotal();
        t.setPartnerCount(1);
        t.setBucket0To30(new BigDecimal("10.00"));
        t.setBucket31To60(new BigDecimal("20.00"));
        t.setBucket61To90(new BigDecimal("30.00"));
        t.setBucketOver90(new BigDecimal("40.00"));
        t.setOutstanding(new BigDecimal("100.00"));
        t.setOverdueAmount(new BigDecimal("90.00"));
        t.setOpenCount(3);
        summary.setTotal(t);

        ExportSheet sheet = ReportExportAssembler.aging(summary);
        assertEquals(List.of("往来单位编码", "往来单位", "0-30 天", "31-60 天", "61-90 天", "90 天以上",
                        "未结合计", "其中逾期", "最长逾期", "单据数"),
                sheet.getColumns().stream().map(c -> c.header()).toList());

        Sheet s = firstSheet(ExcelExporter.write(sheet));
        Row data = rowContaining(s, "鑫达五金厂");
        assertNotNull(data);
        assertEquals(100.0, data.getCell(6).getNumericCellValue(), 1e-9, "未结合计列");
        assertEquals(90.0, data.getCell(7).getNumericCellValue(), 1e-9, "其中逾期列");
        assertTrue(sheet.getNotes().stream().anyMatch(n -> n.contains("当前筛选结果的合计")));
    }

    // ------------------------------------------------------------------ 通用

    @Test
    @DisplayName("T10 空数据也出文件：表头在、能打开、不抛异常")
    void emptyDataStillProducesFile() throws Exception {
        BalanceSheetView view = minimalBalanceSheet();
        view.setRows(List.of());
        byte[] bytes = ExcelExporter.write(ReportExportAssembler.balanceSheet(view));
        assertTrue(bytes.length > 0);
        Sheet s = firstSheet(bytes);
        assertNotNull(rowByName(s, "项目"), "空数据也要有表头");
    }

    @Test
    @DisplayName("T11 文件名：各段以下划线连接、去空格、补 .xlsx")
    void filenameParts() {
        assertEquals("明细账_1405_2026-01-01_2026-12-26.xlsx",
                ExcelResponse.filename("明细账", "1405", "2026-01-01", "2026-12-26"));
        assertEquals("账龄.xlsx", ExcelResponse.filename("账龄", null, " "));
        assertEquals("现金流量表_2026-01-01_2026-12-26.xlsx",
                ExcelResponse.filename("现金流量表", "2026-01-01", "2026-12-26"));
    }

    @Test
    @DisplayName("T12 下载响应：Content-Disposition 用 RFC 5987 UTF-8 编码，不出现裸 +")
    void contentDispositionUtf8() {
        ResponseEntity<byte[]> resp = ExcelResponse.of(new byte[] {1, 2, 3}, "资产负债表_2026-12-26.xlsx");
        String header = resp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        assertNotNull(header);
        assertTrue(header.startsWith("attachment"), header);
        assertTrue(header.contains("filename*=UTF-8''"), header);
        assertTrue(header.contains("%20") || !header.contains("+"), "空格必须编码成 %20 而不是 +：" + header);
        assertEquals(3, resp.getBody().length);
        assertEquals(ExcelResponse.XLSX, resp.getHeaders().getContentType());
    }

    @Test
    @DisplayName("T13 报表层也守 5 万行上限（不是只有内核守）")
    void maxRowsGuardOnReport() {
        BalanceSheetView view = minimalBalanceSheet();
        List<BalanceSheetRow> many = new ArrayList<>();
        for (int i = 0; i < ExcelExporter.MAX_ROWS; i++) {
            many.add(balanceRow("ASSET", "CURRENT", 2, "科目" + i, "1.00", "1.00", false, false));
        }
        view.setRows(many);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> ExcelExporter.write(ReportExportAssembler.balanceSheet(view)));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("超过上限 50000"), ex.getMessage());
    }

    @Test
    @DisplayName("T14 六个导出端点：路径与权限码逐个核对")
    void exportEndpointsContract() throws Exception {
        assertEndpoint("com.yichen.finance.controller.FinanceController", "exportBalanceSheet",
                "/reports/balance-sheet/export", "fin:report");
        assertEndpoint("com.yichen.finance.controller.FinanceController", "exportCashFlow",
                "/reports/cash-flow/export", "fin:report");
        assertEndpoint("com.yichen.finance.controller.ArapController", "exportProfitStatement",
                "/reports/profit/export", "fin:report");
        assertEndpoint("com.yichen.finance.controller.LedgerController", "exportLedger",
                "/reports/ledger/export", "fin:report");
        assertEndpoint("com.yichen.finance.controller.LedgerController", "exportGeneralLedger",
                "/reports/general-ledger/export", "fin:report");
        assertEndpoint("com.yichen.report.controller.AnalysisController", "exportAging",
                "/aging/export", "report:analysis");
    }

    @Test
    @DisplayName("T15 导出端点的权限码与同组查询端点逐字相同（不新开权限，避开坑 49）")
    void exportPermissionEqualsQuery() throws Exception {
        assertSamePermission("com.yichen.finance.controller.FinanceController", "balanceSheet", "exportBalanceSheet");
        assertSamePermission("com.yichen.finance.controller.FinanceController", "cashFlow", "exportCashFlow");
        assertSamePermission("com.yichen.finance.controller.ArapController", "profitStatement", "exportProfitStatement");
        assertSamePermission("com.yichen.finance.controller.LedgerController", "ledger", "exportLedger");
        assertSamePermission("com.yichen.finance.controller.LedgerController", "generalLedger", "exportGeneralLedger");
        assertSamePermission("com.yichen.report.controller.AnalysisController", "aging", "exportAging");
    }

    // ------------------------------------------------------------------ 工具

    private void assertEndpoint(String className, String method, String path, String permission) throws Exception {
        Class<?> type = Class.forName(className);
        var m = type.getDeclaredMethod(method, m0(type, method));
        assertEquals(path, m.getAnnotation(GetMapping.class).value()[0], className + "#" + method + " 路径");
        assertEquals("hasAuthority('" + permission + "')",
                m.getAnnotation(PreAuthorize.class).value(), className + "#" + method + " 权限");
    }

    /** 参数类型在断言里用不到，反射取方法时按参数个数匹配即可。 */
    private Class<?>[] m0(Class<?> type, String method) {
        for (var m : type.getDeclaredMethods()) {
            if (m.getName().equals(method)) {
                return m.getParameterTypes();
            }
        }
        throw new IllegalStateException("找不到方法 " + method);
    }

    private void assertSamePermission(String className, String query, String export) throws Exception {
        Class<?> type = Class.forName(className);
        String q = type.getDeclaredMethod(query, m0(type, query)).getAnnotation(PreAuthorize.class).value();
        String e = type.getDeclaredMethod(export, m0(type, export)).getAnnotation(PreAuthorize.class).value();
        assertEquals(q, e, className + " 的导出权限必须与查询一致");
    }

    private BalanceSheetView minimalBalanceSheet() {
        BalanceSheetView view = new BalanceSheetView();
        view.setDate(LocalDate.of(2026, 12, 26));
        view.setBeginDate(LocalDate.of(2026, 1, 1));
        view.setRows(List.of(balanceRow("ASSET", "CURRENT", 1, "货币资金", "1.00", "1.00", false, false)));
        view.setUnmapped(List.of());
        view.setTotalAssets(new BigDecimal("1.00"));
        view.setTotalLiabilities(BigDecimal.ZERO);
        view.setTotalEquity(new BigDecimal("1.00"));
        view.setTotalLiabEquity(new BigDecimal("1.00"));
        view.setDiff(BigDecimal.ZERO);
        view.setBalanced(true);
        return view;
    }

    private BalanceSheetView.UnmappedRow unmapped(String code) {
        BalanceSheetView.UnmappedRow u = new BalanceSheetView.UnmappedRow();
        u.setCode(code);
        u.setName("科目" + code);
        u.setCategory("ASSET");
        u.setEndAmount(BigDecimal.ONE);
        u.setBeginAmount(BigDecimal.ONE);
        return u;
    }

    private BalanceSheetRow balanceRow(String section, String sub, int level, String name,
                                       String end, String begin, boolean summary, boolean total) {
        BalanceSheetRow r = new BalanceSheetRow();
        r.setSection(section);
        r.setSubSection(sub);
        r.setLevel(level);
        r.setName(name);
        r.setCodes("1001");
        r.setEndAmount(new BigDecimal(end));
        r.setBeginAmount(new BigDecimal(begin));
        r.setSummary(summary);
        r.setTotal(total);
        return r;
    }

    private ProfitStatementRow profitRow(String key, String name, int level, boolean subtotal,
                                         String current, String ytd) {
        ProfitStatementRow r = new ProfitStatementRow();
        r.setKey(key);
        r.setName(name);
        r.setKind("INCOME");
        r.setLevel(level);
        r.setSubtotal(subtotal);
        r.setCurrent(new BigDecimal(current));
        r.setYtd(new BigDecimal(ytd));
        return r;
    }

    private CashFlowSection section(String category, String name, String net, CashFlowRow... rows) {
        CashFlowSection s = new CashFlowSection();
        s.setCategory(category);
        s.setCategoryName(name);
        s.setRows(List.of(rows));
        s.setNet(new BigDecimal(net));
        return s;
    }

    private CashFlowIndirect indirect() {
        CashFlowIndirect ind = new CashFlowIndirect();
        CashFlowIndirectRow r1 = new CashFlowIndirectRow();
        r1.setKey("NET_PROFIT");
        r1.setName("净利润");
        r1.setAmount(new BigDecimal("200.00"));
        r1.setLevel(1);
        r1.setSubtotal(false);
        CashFlowIndirectRow r2 = new CashFlowIndirectRow();
        r2.setKey("OPERATING_NET");
        r2.setName("经营活动产生的现金流量净额");
        r2.setAmount(new BigDecimal("953.10"));
        r2.setLevel(1);
        r2.setSubtotal(true);
        ind.setRows(List.of(r1, r2));
        ind.setNetProfit(new BigDecimal("200.00"));
        ind.setOperatingNet(new BigDecimal("953.10"));
        ind.setDirectOperatingNet(new BigDecimal("953.10"));
        ind.setDiff(BigDecimal.ZERO);
        ind.setReconciled(true);
        ind.setOtherDetail(List.of());
        return ind;
    }

    private SubjectChange subjectChange(String code, String name, String amount) {
        SubjectChange c = new SubjectChange();
        c.setSubjectCode(code);
        c.setSubjectName(name);
        c.setAmount(new BigDecimal(amount));
        return c;
    }

    private GeneralLedgerMonthView month(String m, String opening, String debit, String credit,
                                         String closing, String dir, int vouchers, boolean partial) {
        GeneralLedgerMonthView v = new GeneralLedgerMonthView();
        v.setMonth(m);
        v.setOpeningBalance(new BigDecimal(opening));
        v.setDebit(new BigDecimal(debit));
        v.setCredit(new BigDecimal(credit));
        v.setClosingBalance(new BigDecimal(closing));
        v.setClosingDirection(dir);
        v.setVoucherCount(vouchers);
        v.setPartial(partial);
        return v;
    }

    private XSSFWorkbook workbook(byte[] bytes) throws Exception {
        return new XSSFWorkbook(new ByteArrayInputStream(bytes));
    }

    private Sheet firstSheet(byte[] bytes) throws Exception {
        return workbook(bytes).getSheetAt(0);
    }

    private List<String> columnText(Sheet sheet, int col) {
        List<String> out = new ArrayList<>();
        for (Row row : sheet) {
            String v = text(row.getCell(col));
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private Row rowByName(Sheet sheet, String name) {
        for (Row row : sheet) {
            if (name.equals(text(row.getCell(0)))) {
                return row;
            }
        }
        return null;
    }

    private Row rowContaining(Sheet sheet, String keyword) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                String v = text(cell);
                if (v.contains(keyword)) {
                    return row;
                }
            }
        }
        return null;
    }

    private boolean anyCellContains(Sheet sheet, String keyword) {
        return rowContaining(sheet, keyword) != null;
    }

    private String text(Cell cell) {
        if (cell == null) {
            return "";
        }
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue();
            case NUMERIC -> String.valueOf(cell.getNumericCellValue());
            case BLANK -> "";
            default -> "";
        };
    }

    private boolean bold(Cell cell) {
        return ((XSSFCellStyle) cell.getCellStyle()).getFont().getBold();
    }

    private short fontColor(Cell cell) {
        return ((XSSFCellStyle) cell.getCellStyle()).getFont().getColor();
    }
}
