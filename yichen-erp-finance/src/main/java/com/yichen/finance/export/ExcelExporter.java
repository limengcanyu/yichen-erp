package com.yichen.finance.export;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;

/**
 * 财务报表 Excel 导出内核（M92）。
 *
 * <p>为什么是 POI {@link SXSSFWorkbook} 而不是 XSSF：SXSSF 只把最近 N 行留在内存，其余刷到临时文件，
 * 几万行的明细账也不会把堆打满；同时保留完整的样式 API（{@code XSSF} 的对象模型会为每个单元格建对象）。
 *
 * <p>几条写死的规矩（见 {@code docs/report-export-design.md} §3）：
 * <ol>
 *   <li>金额写<b>数值</b>单元格 + {@code #,##0.00}，不写字符串——财务要在 Excel 里继续求和</li>
 *   <li>合计行写<b>算好的值</b>，不写 {@code SUM(...)} 公式——公式只在 Excel 打开时求值，
 *       程序读取会拿到公式串，而且后端口径（如账龄合计随筛选）会被公式重算覆盖</li>
 *   <li>单元格样式<b>预建复用</b>：每个 workbook 只建一次样式表，不给每个单元格 {@code createCellStyle()}
 *       （POI 单 workbook 样式上限 64000）</li>
 * </ol>
 */
@Slf4j
public final class ExcelExporter {

    /** 单次导出行数上限：超过直接拒，别让「导出全部历史」把 JVM 打满。 */
    public static final int MAX_ROWS = 50_000;

    /** SXSSF 内存窗口：200 行足够，再大也只是多占堆。 */
    private static final int ROW_WINDOW = 200;

    private static final String FMT_MONEY = "#,##0.00";
    private static final String FMT_INTEGER = "#,##0";
    private static final String FMT_DATE = "yyyy-mm-dd";

    private ExcelExporter() {
    }

    /**
     * 生成 xlsx 字节。
     *
     * @throws BusinessException 行数超限（{@code 10001}）或生成失败（{@code 10005}）
     */
    public static byte[] write(ExportSheet... sheets) {
        if (sheets == null || sheets.length == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "没有可导出的内容");
        }
        int totalRows = 0;
        for (ExportSheet sheet : sheets) {
            if (sheet == null) {
                continue;
            }
            totalRows += sheet.getRows().size() + sheet.getFooters().size();
        }
        if (totalRows > MAX_ROWS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "本次导出行数 " + totalRows + " 超过上限 " + MAX_ROWS + "，请缩小查询范围");
        }

        long start = System.currentTimeMillis();
        try (SXSSFWorkbook workbook = new SXSSFWorkbook(ROW_WINDOW)) {
            workbook.setCompressTempFiles(true);
            Styles styles = new Styles(workbook);
            for (ExportSheet sheet : sheets) {
                if (sheet != null) {
                    writeSheet(workbook, styles, sheet);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(4096, totalRows * 64));
            workbook.write(out);
            byte[] bytes = out.toByteArray();
            log.info("导出 Excel：sheets={} rows={} bytes={} 耗时 {}ms",
                    sheets.length, totalRows, bytes.length, System.currentTimeMillis() - start);
            return bytes;
        } catch (IOException e) {
            log.error("导出 Excel 失败", e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "生成 Excel 失败：" + e.getMessage());
        }
    }

    private static void writeSheet(SXSSFWorkbook workbook, Styles styles, ExportSheet def) {
        List<ExportColumn> columns = def.getColumns();
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("sheet「" + def.getName() + "」没有列定义");
        }
        Sheet sheet = workbook.createSheet(def.getName());
        int colCount = columns.size();
        for (int i = 0; i < colCount; i++) {
            // Excel 列宽单位是 1/256 字符
            sheet.setColumnWidth(i, columns.get(i).widthChars() * 256);
        }

        int rowIdx = 0;
        if (!def.getTitle().isBlank()) {
            Row titleRow = sheet.createRow(rowIdx);
            titleRow.setHeightInPoints(24);
            cell(titleRow, 0, def.getTitle(), styles.title);
            merge(sheet, rowIdx, colCount);
            rowIdx++;
        }
        for (String note : def.getNotes()) {
            Row noteRow = sheet.createRow(rowIdx);
            cell(noteRow, 0, note, styles.note);
            merge(sheet, rowIdx, colCount);
            rowIdx++;
        }

        Row header = sheet.createRow(rowIdx);
        header.setHeightInPoints(18);
        for (int i = 0; i < colCount; i++) {
            cell(header, i, columns.get(i).header(), styles.header);
        }
        sheet.createFreezePane(0, rowIdx + 1);
        rowIdx++;

        for (ExportRow spec : def.getRows()) {
            writeRow(sheet, styles, columns, rowIdx++, spec);
        }
        for (ExportRow spec : def.getFooters()) {
            writeRow(sheet, styles, columns, rowIdx++, spec);
        }
    }

    private static void writeRow(Sheet sheet, Styles styles, List<ExportColumn> columns, int rowIdx, ExportRow spec) {
        List<Object> cells = spec.cells();
        if (spec.groupTitle()) {
            Row row = sheet.createRow(rowIdx);
            Object head = cells.isEmpty() ? null : cells.get(0);
            cell(row, 0, head == null ? "" : String.valueOf(head), styles.groupTitle);
            merge(sheet, rowIdx, columns.size());
            return;
        }
        if (cells.size() > columns.size()) {
            throw new IllegalArgumentException("第 " + (rowIdx + 1) + " 行有 " + cells.size()
                    + " 个值，超过列数 " + columns.size());
        }
        Row row = sheet.createRow(rowIdx);
        for (int i = 0; i < columns.size(); i++) {
            Object value = i < cells.size() ? cells.get(i) : null;
            Cell cell = row.createCell(i);
            CellStyle style = styleFor(styles, columns.get(i).kind(), spec);
            cell.setCellStyle(style);
            writeValue(cell, value);
        }
    }

    private static CellStyle styleFor(Styles styles, ExportColumn.Kind kind, ExportRow spec) {
        if (spec.danger()) {
            return styles.danger;
        }
        CellStyle base = switch (kind) {
            case MONEY -> styles.money;
            case INTEGER -> styles.integer;
            case DATE -> styles.date;
            case TEXT -> styles.text;
        };
        if (!spec.bold()) {
            return base;
        }
        return switch (kind) {
            case MONEY -> styles.moneyBold;
            case INTEGER -> styles.integerBold;
            case DATE -> styles.dateBold;
            case TEXT -> styles.textBold;
        };
    }

    private static void writeValue(Cell cell, Object value) {
        if (value == null) {
            // 「没有这个值」写空白单元格（保留样式但不落值），不能写成 0
            return;
        }
        if (value instanceof BigDecimal decimal) {
            cell.setCellValue(decimal.doubleValue());
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short) {
            cell.setCellValue(((Number) value).doubleValue());
        } else if (value instanceof LocalDate localDate) {
            cell.setCellValue(Date.from(localDate.atStartOfDay(ZoneId.systemDefault()).toInstant()));
        } else if (value instanceof Date date) {
            cell.setCellValue(date);
        } else if (value instanceof Boolean bool) {
            cell.setCellValue(bool);
        } else {
            cell.setCellValue(String.valueOf(value));
        }
    }

    private static void cell(Row row, int index, String value, CellStyle style) {
        Cell cell = row.createCell(index);
        cell.setCellStyle(style);
        if (value != null) {
            cell.setCellValue(value);
        }
    }

    private static void merge(Sheet sheet, int rowIdx, int colCount) {
        if (colCount > 1) {
            sheet.addMergedRegion(new CellRangeAddress(rowIdx, rowIdx, 0, colCount - 1));
        }
    }

    /** 每个 workbook 只建一次的样式表。 */
    private static final class Styles {

        final CellStyle title;
        final CellStyle note;
        final CellStyle header;
        final CellStyle groupTitle;
        final CellStyle text;
        final CellStyle textBold;
        final CellStyle money;
        final CellStyle moneyBold;
        final CellStyle integer;
        final CellStyle integerBold;
        final CellStyle date;
        final CellStyle dateBold;
        final CellStyle danger;

        Styles(SXSSFWorkbook wb) {
            Font titleFont = font(wb, true, (short) 14, IndexedColors.BLACK);
            Font noteFont = font(wb, false, (short) 9, IndexedColors.GREY_50_PERCENT);
            Font headerFont = font(wb, true, (short) 10, IndexedColors.BLACK);
            Font boldFont = font(wb, true, (short) 10, IndexedColors.BLACK);
            Font normalFont = font(wb, false, (short) 10, IndexedColors.BLACK);
            Font dangerFont = font(wb, false, (short) 10, IndexedColors.RED);

            title = wb.createCellStyle();
            title.setFont(titleFont);
            title.setAlignment(HorizontalAlignment.CENTER);
            title.setVerticalAlignment(VerticalAlignment.CENTER);

            note = wb.createCellStyle();
            note.setFont(noteFont);
            note.setAlignment(HorizontalAlignment.LEFT);
            note.setVerticalAlignment(VerticalAlignment.CENTER);
            note.setWrapText(false);

            header = wb.createCellStyle();
            header.setFont(headerFont);
            header.setAlignment(HorizontalAlignment.CENTER);
            header.setVerticalAlignment(VerticalAlignment.CENTER);
            header.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            border(header);

            groupTitle = wb.createCellStyle();
            groupTitle.setFont(boldFont);
            groupTitle.setAlignment(HorizontalAlignment.LEFT);

            text = base(wb, normalFont, HorizontalAlignment.LEFT, null);
            textBold = base(wb, boldFont, HorizontalAlignment.LEFT, null);
            money = base(wb, normalFont, HorizontalAlignment.RIGHT, FMT_MONEY);
            moneyBold = base(wb, boldFont, HorizontalAlignment.RIGHT, FMT_MONEY);
            integer = base(wb, normalFont, HorizontalAlignment.RIGHT, FMT_INTEGER);
            integerBold = base(wb, boldFont, HorizontalAlignment.RIGHT, FMT_INTEGER);
            date = base(wb, normalFont, HorizontalAlignment.CENTER, FMT_DATE);
            dateBold = base(wb, boldFont, HorizontalAlignment.CENTER, FMT_DATE);

            danger = base(wb, dangerFont, HorizontalAlignment.LEFT, null);
        }

        private static CellStyle base(SXSSFWorkbook wb, Font font, HorizontalAlignment align, String format) {
            CellStyle style = wb.createCellStyle();
            style.setFont(font);
            style.setAlignment(align);
            style.setVerticalAlignment(VerticalAlignment.CENTER);
            if (format != null) {
                style.setDataFormat(wb.createDataFormat().getFormat(format));
            }
            return style;
        }

        private static Font font(SXSSFWorkbook wb, boolean bold, short size, IndexedColors color) {
            Font font = wb.createFont();
            font.setBold(bold);
            font.setFontHeightInPoints(size);
            font.setColor(color.getIndex());
            return font;
        }

        private static void border(CellStyle style) {
            style.setBorderTop(BorderStyle.THIN);
            style.setBorderBottom(BorderStyle.THIN);
            style.setBorderLeft(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
        }
    }
}
