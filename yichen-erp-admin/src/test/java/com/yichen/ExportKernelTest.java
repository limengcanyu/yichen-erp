package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.finance.export.ExcelExporter;
import com.yichen.finance.export.ExportColumn;
import com.yichen.finance.export.ExportRow;
import com.yichen.finance.export.ExportSheet;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M92 导出内核的纯单元测试（不起 Spring 上下文）。
 *
 * <p>这组用例的第一职责是回答「POI 5.4.1 + XMLBeans 5.3 在本机 JDK 25 上能不能生成并读回」——
 * 它是 M92 唯一的技术不确定性，所以放在写端点之前先跑通。读回一律用 {@link XSSFWorkbook}，
 * 断的是真实解析出来的单元格类型、数字格式、加粗与合并，不做字符串包含。
 */
@DisplayName("M92 导出内核（生成 + POI 读回）")
class ExportKernelTest {

    @Test
    @DisplayName("生成后能被 POI 读回：标题/说明/表头/数值类型/数字格式/加粗/合并/冻结")
    void roundTrip() throws Exception {
        List<ExportColumn> columns = List.of(
                ExportColumn.text("项目", 30),
                ExportColumn.money("期末余额", 16),
                ExportColumn.date("日期", 12),
                ExportColumn.integer("笔数", 8));
        List<ExportRow> rows = List.of(
                ExportRow.group("一、流动资产"),
                ExportRow.of("货币资金", new BigDecimal("2953.1"), LocalDate.of(2026, 12, 26), 12),
                ExportRow.of("存货", new BigDecimal("74852.4841"), null, null),
                ExportRow.bold("合计", new BigDecimal("77805.5841"), null, 12));
        ExportSheet sheet = ExportSheet.of("资产负债表", "资产负债表",
                ExportSheet.notes("截止日 2026-12-26", "年初 2025-12-31"), columns, rows, List.of());

        byte[] bytes = ExcelExporter.write(sheet);
        assertTrue(bytes.length > 3000, "xlsx 至少几 KB，实际 " + bytes.length);

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet s = wb.getSheet("资产负债表");
            assertNotNull(s, "sheet 名必须是「资产负债表」");

            assertEquals("资产负债表", s.getRow(0).getCell(0).getStringCellValue(), "第 1 行是大标题");
            assertEquals("截止日 2026-12-26", s.getRow(1).getCell(0).getStringCellValue(), "第 2 行起是说明");

            // 0=标题, 1..2=说明, 3=表头
            Row header = s.getRow(3);
            assertEquals("项目", header.getCell(0).getStringCellValue());
            assertEquals("期末余额", header.getCell(1).getStringCellValue());
            assertEquals("日期", header.getCell(2).getStringCellValue());
            assertEquals("笔数", header.getCell(3).getStringCellValue());

            assertEquals("一、流动资产", s.getRow(4).getCell(0).getStringCellValue(), "分组标题行");

            Cell money = s.getRow(5).getCell(1);
            assertEquals(CellType.NUMERIC, money.getCellType(), "金额必须是数值单元格，不能是字符串");
            assertEquals("#,##0.00", money.getCellStyle().getDataFormatString());
            assertEquals(2953.1, money.getNumericCellValue(), 0.00005, "BigDecimal → double 误差应在 1e-5 内");

            Cell date = s.getRow(5).getCell(2);
            assertEquals(CellType.NUMERIC, date.getCellType(), "日期必须是日期单元格");
            assertEquals("yyyy-mm-dd", date.getCellStyle().getDataFormatString());

            Cell blank = s.getRow(6).getCell(2);
            assertTrue(blank == null || blank.getCellType() == CellType.BLANK,
                    "null 值写空白，不能写成 0");

            Cell total = s.getRow(7).getCell(1);
            assertTrue(wb.getFontAt(total.getCellStyle().getFontIndex()).getBold(), "合计行必须加粗");

            assertTrue(s.getNumMergedRegions() >= 3, "标题 + 两条说明 + 分组行至少 3 处合并，实际 "
                    + s.getNumMergedRegions());
            assertNotNull(s.getPaneInformation(), "表头下必须冻结");
            assertTrue(s.getPaneInformation().isFreezePane());
        }
    }

    @Test
    @DisplayName("多 sheet：现金流「主表 + 补充资料」各一个 sheet")
    void multipleSheets() throws Exception {
        List<ExportColumn> columns = List.of(ExportColumn.text("项目", 40), ExportColumn.money("金额", 16));
        byte[] bytes = ExcelExporter.write(
                ExportSheet.of("现金流量表", "现金流量表", null, columns,
                        List.of(ExportRow.of("经营活动产生的现金流量净额", new BigDecimal("953.1"))), List.of()),
                ExportSheet.of("补充资料", "补充资料（间接法）", null, columns,
                        List.of(ExportRow.of("净利润", new BigDecimal("2133.4157"))), List.of()));

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("现金流量表", wb.getSheetName(0));
            assertEquals("补充资料", wb.getSheetName(1));
            assertEquals("补充资料（间接法）", wb.getSheetAt(1).getRow(0).getCell(0).getStringCellValue());
        }
    }

    @Test
    @DisplayName("行数超上限 → 10001，消息带实际行数与上限")
    void tooManyRows() {
        List<ExportRow> rows = new ArrayList<>();
        for (int i = 0; i <= ExcelExporter.MAX_ROWS; i++) {
            rows.add(ExportRow.of("x"));
        }
        ExportSheet sheet = ExportSheet.of("s", "t", List.of(ExportColumn.text("c", 10)), rows, List.of());

        BusinessException ex = assertThrows(BusinessException.class, () -> ExcelExporter.write(sheet));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("超过上限 50000"), ex.getMessage());
    }

    @Test
    @DisplayName("sheet 名清洗：非法字符替换、超 31 字符截断、空名给 Sheet")
    void sheetNameSanitized() throws Exception {
        List<ExportColumn> columns = List.of(ExportColumn.text("c", 10));
        byte[] bytes = ExcelExporter.write(
                ExportSheet.of("a/b:c*d?e[f]g", "t", null, columns, List.of(ExportRow.of("1")), List.of()),
                ExportSheet.of("一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十一二", "t",
                        null, columns, List.of(ExportRow.of("2")), List.of()),
                ExportSheet.of("  ", "t", null, columns, List.of(ExportRow.of("3")), List.of()));

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertEquals("a_b_c_d_e_f_g", wb.getSheetName(0));
            assertEquals(31, wb.getSheetName(1).length(), "超 31 字符必须截断，否则 POI 抛错");
            assertEquals("Sheet", wb.getSheetName(2), "空名兜底");
        }
    }

    @Test
    @DisplayName("行值多于列数 → IllegalArgumentException，不静默丢弃")
    void tooManyCells() {
        ExportSheet sheet = ExportSheet.of("s", "t", null,
                List.of(ExportColumn.text("c", 10)), List.of(ExportRow.of("a", "b")), List.of());
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> ExcelExporter.write(sheet));
        assertTrue(ex.getMessage().contains("超过列数"), ex.getMessage());
    }

    @Test
    @DisplayName("红字行：字体颜色是 RED")
    void dangerRowIsRed() throws Exception {
        byte[] bytes = ExcelExporter.write(ExportSheet.of("校验", "校验", null,
                List.of(ExportColumn.text("c", 30)),
                List.of(ExportRow.of("正常"), ExportRow.danger("校验不平 diff=904.20")), List.of()));
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet s = wb.getSheet("校验");
            // 0=标题, 1=表头, 2=正常行, 3=红字行
            Cell normal = s.getRow(2).getCell(0);
            Cell danger = s.getRow(3).getCell(0);
            assertEquals(org.apache.poi.ss.usermodel.IndexedColors.RED.getIndex(),
                    wb.getFontAt(danger.getCellStyle().getFontIndex()).getColor(),
                    "校验不平必须是红字");
            assertEquals(org.apache.poi.ss.usermodel.IndexedColors.BLACK.getIndex(),
                    wb.getFontAt(normal.getCellStyle().getFontIndex()).getColor());
        }
    }
}
