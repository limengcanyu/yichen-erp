package com.yichen.base.imports;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 读导入用的 xlsx（M93）。
 *
 * <p><b>将来换 fastexcel-reader 只改这一个类</b>：它对外只有 {@link #headers()} 与
 * {@link #rows(int)}，其它类不知道底下是 POI。当前不换的理由见设计 §1.5/§2 A：
 * 5000 行实测 1.19 秒、堆增 80MB，而换库要多拖一条 aalto-xml 依赖。
 *
 * <p><b>取数规则（设计 D3）必须按单元格类型走，不能用 {@code DataFormatter}</b>：
 * 实测 {@code #,##0.00} 格式下它会把 {@code 12.3456} 读成 {@code 12.35}（精度丢失）、
 * 把 {@code 12345.6} 读成 {@code 12,345.60}（{@code BigDecimal} 直接抛异常）。
 */
public final class ExcelImportReader implements Closeable {

    /** 单次导入的数据行上限（不含表头）：5000 行实测 1.19 秒，再大就该拆文件或走异步 */
    public static final int MAX_ROWS = 5000;

    private final Workbook workbook;
    private final Sheet sheet;
    private final List<String> headers = new ArrayList<>();
    private final Map<String, Integer> columnIndex = new LinkedHashMap<>();
    private final int headerRowIndex;

    public ExcelImportReader(InputStream in) {
        try {
            PushbackInputStream pin = new PushbackInputStream(in, 8);
            byte[] head = pin.readNBytes(8);
            if (head.length < 8) {
                throw fileError("文件内容为空或不是有效的 xlsx");
            }
            if (isOle2(head)) {
                throw fileError("不支持 .xls（Excel 97-2003）格式，请另存为 .xlsx 后重试");
            }
            if (!isZip(head)) {
                throw fileError("不是有效的 .xlsx 文件");
            }
            pin.unread(head);
            this.workbook = new XSSFWorkbook(pin);
            if (workbook.getNumberOfSheets() == 0) {
                throw fileError("文件里没有工作表");
            }
            this.sheet = workbook.getSheetAt(0);
            this.headerRowIndex = findHeaderRow();
            if (headerRowIndex < 0) {
                throw fileError("第一个工作表是空的，请使用下载的模板填写数据");
            }
            readHeaders();
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // .xls 改后缀、zip 损坏、加密文件都会走到这里：不能把 POI 的堆栈丢给用户
            throw fileError("解析 xlsx 失败，请确认文件未加密且由 Excel 正常保存：" + e.getMessage());
        }
    }

    /** 表头顺序与文件一致；未声明的列在 {@link #rows(int)} 里天然被忽略 */
    public List<String> headers() {
        return List.copyOf(headers);
    }

    /**
     * 读数据行（表头之后）。
     *
     * <p>全空行跳过（用户常在末尾留空行）；超过 {@code maxRows} 整份拒绝——
     * 不静默截断，否则用户以为全导进去了。
     */
    public List<ImportRow> rows(int maxRows) {
        List<ImportRow> out = new ArrayList<>();
        int last = sheet.getLastRowNum();
        for (int r = headerRowIndex + 1; r <= last; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            Map<String, String> values = new LinkedHashMap<>();
            boolean any = false;
            for (Map.Entry<String, Integer> e : columnIndex.entrySet()) {
                String text = cellText(row.getCell(e.getValue(), Row.MissingCellPolicy.RETURN_BLANK_AS_NULL));
                values.put(e.getKey(), text);
                if (text != null) {
                    any = true;
                }
            }
            if (!any) {
                continue;
            }
            if (out.size() >= maxRows) {
                throw fileError("数据行超过上限 " + maxRows + " 行，请拆分成多个文件导入");
            }
            out.add(ImportRow.of(r + 1, values));
        }
        return out;
    }

    @Override
    public void close() throws IOException {
        workbook.close();
    }

    // ---------------------------------------------------------------- 内部

    /** 第一个非空行即表头：用户有时在上面留了标题行或空行 */
    private int findHeaderRow() {
        int last = sheet.getLastRowNum();
        for (int r = 0; r <= last; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            for (int c = row.getFirstCellNum(); c >= 0 && c < row.getLastCellNum(); c++) {
                String text = cellText(row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL));
                if (text != null) {
                    return r;
                }
            }
        }
        return -1;
    }

    private void readHeaders() {
        Row row = sheet.getRow(headerRowIndex);
        int lastCell = row.getLastCellNum();
        for (int c = 0; c < lastCell; c++) {
            String text = cellText(row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL));
            if (text == null) {
                continue;
            }
            headers.add(text);
            // 同名表头只认第一列：用户复制粘贴常造出两个「物料编码」，取后者会让前者的数据静默丢失
            columnIndex.putIfAbsent(text, c);
        }
        if (headers.isEmpty()) {
            throw fileError("表头是空的，请使用下载的模板填写数据");
        }
    }

    /**
     * 单元格 → 字符串（D3）。
     *
     * <p>日期单元格给 {@code yyyy-MM-dd}：v1 三张主数据没有日期列，万一用户把某列设成日期格式，
     * 按 ISO 文本取比报错更宽容，也不会像 {@code DataFormatter} 那样给出 {@code 12/26/26} 这种区域格式。
     */
    private static String cellText(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            type = cell.getCachedFormulaResultType();
        }
        return switch (type) {
            case STRING -> clean(cell.getStringCellValue());
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) {
                    yield cell.getLocalDateTimeCellValue().toLocalDate().toString();
                }
                yield clean(NumberToTextConverter.toText(cell.getNumericCellValue()));
            }
            case BOOLEAN -> cell.getBooleanCellValue() ? "TRUE" : "FALSE";
            // 错误值（#REF! / #DIV/0!）按文本回传，让列的类型解析去报「不是有效数字」，用户能看到原文
            case ERROR -> "#ERROR!";
            default -> null;
        };
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.replace('\u00A0', ' ').replace('\u3000', ' ').trim();
        return s.isEmpty() ? null : s;
    }

    private static boolean isZip(byte[] head) {
        return head[0] == 'P' && head[1] == 'K';
    }

    private static boolean isOle2(byte[] head) {
        return (head[0] & 0xFF) == 0xD0 && (head[1] & 0xFF) == 0xCF
                && (head[2] & 0xFF) == 0x11 && (head[3] & 0xFF) == 0xE0;
    }

    private static BusinessException fileError(String message) {
        return new BusinessException(ErrorCode.PARAM_ERROR, message);
    }
}
