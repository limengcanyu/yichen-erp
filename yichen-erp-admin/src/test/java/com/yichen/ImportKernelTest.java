package com.yichen;

import com.yichen.base.imports.ExcelImportReader;
import com.yichen.base.imports.ImportChecks;
import com.yichen.base.imports.ImportColumn;
import com.yichen.base.imports.ImportContext;
import com.yichen.base.imports.ImportError;
import com.yichen.base.imports.ImportKernel;
import com.yichen.base.imports.ImportResult;
import com.yichen.base.imports.ImportRow;
import com.yichen.base.imports.ImportSpec;
import com.yichen.base.imports.RowError;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M93 导入内核的纯单元测试（不起 Spring 上下文，用 POI 现造 xlsx）。
 *
 * <p>被测的是「读文件 → 表头匹配 → 批量查重 → 逐行校验 → 整份拒绝或写入」这条链路，
 * 与具体主数据无关——所以用一份 5 列的假 spec（编码 / 名称 / 数量 / 天数 / 追踪），
 * 把三份真实 spec 的字段细节留给 {@code MasterDataImportTest}。
 */
class ImportKernelTest {

    private static final ImportKernel KERNEL = new ImportKernel();

    // ------------------------------------------------------------------ 用例

    @Test
    @DisplayName("T1 三行正常数据：按表头名取值、金额与整数解析、全部写入")
    void happyPath() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "12.3456", "7", "按批次"},
                new Object[]{"M-2", "螺母", 3, 0, "不追踪"},
                new Object[]{"M-3", "垫片", "¥1,234.5", "30天", null}), spec, false);

        assertEquals(3, r.getTotal());
        assertEquals(3, r.getCreated());
        assertEquals(0, r.getFailed());
        assertTrue(r.getErrors().isEmpty());
        assertEquals(3, spec.inserted.size());
        assertEquals("M-1", spec.inserted.get(0).code());
        assertEquals(new BigDecimal("12.3456"), spec.inserted.get(0).qty());
        // 千分位逗号 + ¥ 被清掉（用户从别处复制带格式的数字）
        assertEquals(new BigDecimal("1234.5000"), spec.inserted.get(2).qty());
        // 「30天」这种带单位的整数
        assertEquals(30, spec.inserted.get(2).days());
        // 中文别名 → 代码值；空 → 默认值
        assertEquals("LOT", spec.inserted.get(0).tracking());
        assertEquals("NONE", spec.inserted.get(1).tracking());
        assertEquals("NONE", spec.inserted.get(2).tracking());
    }

    @Test
    @DisplayName("T2 缺必需列整份拒绝，提示里点名缺哪列、文件里有什么列")
    void missingRequiredColumn() {
        FakeSpec spec = new FakeSpec();
        BusinessException e = assertThrows(BusinessException.class, () -> KERNEL.run(
                xlsx(new String[]{"名称", "数量"}, new Object[]{"螺栓", "1"}), spec, false));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("缺少必需列：编码"), e.getMessage());
        assertTrue(e.getMessage().contains("当前文件表头：名称、数量"), e.getMessage());
        assertTrue(spec.inserted.isEmpty());
    }

    @Test
    @DisplayName("T3 表头前有标题行/空行时，取第一个非空行作表头")
    void headerNotAtFirstRow() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsxWithLeadingRows(2,
                new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "2", null}), spec, false);
        assertEquals(1, r.getCreated());
        assertEquals("M-1", spec.inserted.get(0).code());
        // 物理行号：空行 1、2 + 表头 3 + 数据 4
        assertEquals(4, spec.rows().get(0));
    }

    @Test
    @DisplayName("T4 未声明的多余列被忽略，并在结果里回报列名")
    void ignoredColumns() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪", "内部备注", "创建人"},
                new Object[]{"M-1", "螺栓", "1", "2", null, "x", "admin"}), spec, false);
        assertEquals(1, r.getCreated());
        assertEquals(List.of("内部备注", "创建人"), List.copyOf(r.getIgnoredColumns()));
    }

    @Test
    @DisplayName("T5 全空行被跳过，不产生错误也不计入 total")
    void blankRowsSkipped() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "2", null},
                new Object[]{null, null, null, null, null},
                new Object[]{"M-2", "螺母", "1", "2", null}), spec, false);
        assertEquals(2, r.getTotal());
        assertEquals(2, r.getCreated());
    }

    @Test
    @DisplayName("T6 数据行超过 5000 行整份拒绝，不静默截断")
    void tooManyRows() {
        FakeSpec spec = new FakeSpec();
        Object[][] rows = new Object[ExcelImportReader.MAX_ROWS + 1][];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new Object[]{"M-" + i, "物料" + i, "1", "0", null};
        }
        BusinessException e = assertThrows(BusinessException.class, () -> KERNEL.run(
                xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"}, rows), spec, false));
        assertTrue(e.getMessage().contains("超过上限 5000 行"), e.getMessage());
        assertTrue(spec.inserted.isEmpty());
    }

    @Test
    @DisplayName("T7 编码在库里已存在：该行报错，整份一行不写")
    void existingCodeBlocksWholeFile() {
        FakeSpec spec = new FakeSpec();
        spec.existing = Set.of("M-2");
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "0", null},
                new Object[]{"M-2", "螺母", "1", "0", null}), spec, false);

        assertEquals(0, r.getCreated());
        assertEquals(1, r.getFailed());
        assertEquals(1, r.getTotalErrors());
        assertTrue(r.getErrors().get(0).message().contains("编码「M-2」已存在"));
        assertEquals(3, r.getErrors().get(0).rowNum());
        assertTrue(spec.inserted.isEmpty(), "整份拒绝：一行错就一行都不写");
    }

    @Test
    @DisplayName("T8 文件内编码重复：两行都报错并互指行号")
    void duplicateCodeInFile() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "0", null},
                new Object[]{"M-1", "螺母", "1", "0", null}), spec, false);

        assertEquals(2, r.getFailed());
        assertEquals(2, r.getTotalErrors());
        // 第 3 行是「后到者」，先记它的错误；第 2 行的错误随后补上（两条互指，改一行不够）
        assertEquals(3, r.getErrors().get(0).rowNum());
        assertEquals("与第 2 行编码重复", r.getErrors().get(0).message());
        assertEquals(2, r.getErrors().get(1).rowNum());
        assertEquals("与第 3 行编码重复", r.getErrors().get(1).message());
    }

    @Test
    @DisplayName("T9 必填为空：由 checkFields 报（一行可带多条问题）")
    void requiredFieldMissing() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", null, null, null, null}), spec, false);

        assertEquals(1, r.getFailed());
        // checkFields 返回了「名称不能为空」+「数量必须 > 0」两条，一次报全
        assertEquals(2, r.getTotalErrors());
        List<String> messages = r.getErrors().stream().map(ImportError::message).toList();
        assertTrue(messages.contains("名称不能为空"), messages.toString());
        assertTrue(messages.contains("数量必须大于 0"), messages.toString());
        // 行级错误的列名为 null，前端只显示「第 N 行：...」
        assertTrue(r.getErrors().stream().allMatch(err -> err.column() == null));
    }

    @Test
    @DisplayName("T10 金额不是数字：报错带列名与原始值，用户能定位到单元格")
    void invalidNumber() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "十二", "0", null}), spec, false);

        assertEquals(1, r.getFailed());
        ImportError err = r.getErrors().get(0);
        assertEquals("数量", err.column());
        assertTrue(err.message().contains("「十二」不是有效数字"), err.message());
        assertEquals("第 2 行「数量」：「十二」不是有效数字", err.display());
    }

    @Test
    @DisplayName("T11 错误清单上限 200 条，totalErrors 与实际错误数一致")
    void errorsTruncated() {
        FakeSpec spec = new FakeSpec();
        Object[][] rows = new Object[300][];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new Object[]{"M-" + i, null, "1", "0", null};
        }
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"}, rows), spec, false);

        assertEquals(300, r.getFailed());
        assertEquals(300, r.getTotalErrors());
        assertEquals(ImportResult.MAX_ERRORS, r.getErrors().size());
        assertTrue(r.isErrorsTruncated());
        assertTrue(spec.inserted.isEmpty());
    }

    @Test
    @DisplayName("T12 dryRun 不写库，但 wouldCreate 给出预计行数（且照样跑查重）")
    void dryRunDoesNotInsert() {
        FakeSpec spec = new FakeSpec();
        spec.existing = Set.of("M-2");
        ImportResult ok = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "0", null},
                new Object[]{"M-3", "螺母", "1", "0", null}), spec, true);
        assertTrue(ok.isDryRun());
        assertEquals(2, ok.getWillCreate());
        assertEquals(0, ok.getCreated());
        assertTrue(spec.inserted.isEmpty());

        ImportResult withDup = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-2", "螺栓", "1", "0", null}), spec, true);
        assertEquals(1, withDup.getFailed(), "dryRun 也必须能报出「编码已存在」");
        assertEquals(0, withDup.getWillCreate());
    }

    @Test
    @DisplayName("T13 .xls（OLE2 头）被拒，提示另存为 xlsx")
    void rejectLegacyXls() {
        byte[] ole2 = new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1, 0, 0, 0, 0};
        BusinessException e = assertThrows(BusinessException.class,
                () -> KERNEL.run(new ByteArrayInputStream(ole2), new FakeSpec(), false));
        assertTrue(e.getMessage().contains(".xls"), e.getMessage());
    }

    @Test
    @DisplayName("T14 表头全空 / 没有数据行：给出可操作的提示")
    void emptyFile() {
        BusinessException noHeader = assertThrows(BusinessException.class,
                () -> KERNEL.run(xlsx(new String[]{}, new Object[]{}), new FakeSpec(), false));
        assertTrue(noHeader.getMessage().contains("空的"), noHeader.getMessage());

        BusinessException noData = assertThrows(BusinessException.class,
                () -> KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"}), new FakeSpec(), false));
        assertTrue(noData.getMessage().contains("没有数据行"), noData.getMessage());
    }

    @Test
    @DisplayName("T15 大小写不敏感的枚举代码值也认（LOT / lot 都行）")
    void enumAcceptsCodeCaseInsensitive() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "0", "lot"},
                new Object[]{"M-2", "螺母", "1", "0", "按序列号"}), spec, false);
        assertEquals(2, r.getCreated());
        assertEquals("LOT", spec.inserted.get(0).tracking());
        assertEquals("SERIAL", spec.inserted.get(1).tracking());
    }

    @Test
    @DisplayName("原地修改：非法枚举值报错并列出可选值")
    void invalidEnumValue() {
        FakeSpec spec = new FakeSpec();
        ImportResult r = KERNEL.run(xlsx(new String[]{"编码", "名称", "数量", "天数", "追踪"},
                new Object[]{"M-1", "螺栓", "1", "0", "按斤"}), spec, false);
        assertEquals(1, r.getFailed());
        assertEquals("追踪", r.getErrors().get(0).column());
        assertTrue(r.getErrors().get(0).message().contains("按斤"), r.getErrors().get(0).message());
        assertTrue(r.getErrors().get(0).message().contains("按批次"), "应列出可选值");
    }

    // ------------------------------------------------------------------ 假 spec

    private record Item(String code, String name, BigDecimal qty, Integer days, String tracking) {
    }

    /** 5 列的假主数据：编码(必填) / 名称(必填) / 数量(MONEY) / 天数(INTEGER) / 追踪(枚举) */
    private static final class FakeSpec implements ImportSpec<Item> {

        private static final Map<String, String> TRACKING = new LinkedHashMap<>();

        static {
            TRACKING.put("不追踪", "NONE");
            TRACKING.put("按批次", "LOT");
            TRACKING.put("按序列号", "SERIAL");
        }

        private Set<String> existing = Set.of();
        private final List<Item> inserted = new ArrayList<>();
        private final List<Integer> rows = new ArrayList<>();

        @Override
        public String name() {
            return "假主数据";
        }

        @Override
        public String codeHeader() {
            return "编码";
        }

        @Override
        public List<ImportColumn> columns() {
            return List.of(
                    ImportColumn.text("编码", true, "唯一", "M-1"),
                    ImportColumn.text("名称", true, "必填", "螺栓"),
                    ImportColumn.money("数量", "≥0", "1"),
                    ImportColumn.integer("天数", "0~3650", "7"),
                    ImportColumn.text("追踪", false, "不追踪/按批次/按序列号", "按批次"));
        }

        @Override
        public ImportContext prefetch(List<ImportRow> rows) {
            rows.forEach(r -> this.rows.add(r.rowNum()));
            return ImportContext.EMPTY;
        }

        @Override
        public Item map(ImportRow row, ImportContext ctx) {
            return new Item(row.get("编码"), row.get("名称"),
                    ImportChecks.orZero(row.decimal("数量", 4)),
                    row.integer("天数") == null ? 0 : row.integer("天数"),
                    row.enumValue("追踪", TRACKING, "NONE"));
        }

        @Override
        public List<String> checkFields(Item item) {
            List<String> issues = new ArrayList<>();
            if (item.name() == null) {
                issues.add("名称不能为空");
            }
            if (item.qty() == null || item.qty().signum() <= 0) {
                issues.add("数量必须大于 0");
            }
            return issues;
        }

        @Override
        public void insert(Item entity) {
            inserted.add(entity);
        }

        @Override
        public Set<String> existingCodes(Collection<String> codes) {
            return codes.stream().filter(existing::contains).collect(Collectors.toSet());
        }

        List<Integer> rows() {
            return rows;
        }
    }

    // ------------------------------------------------------------------ 造 xlsx

    @SafeVarargs
    private static ByteArrayInputStream xlsx(String[] headers, Object[]... rows) {
        return xlsxWithLeadingRows(0, headers, rows);
    }

    /** 表头前留 {@code leadingRows} 个空行（模拟用户在上面写了标题又删掉的情况） */
    private static ByteArrayInputStream xlsxWithLeadingRows(int leadingRows, String[] headers, Object[]... rows) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("数据");
            for (int i = 0; i < leadingRows; i++) {
                sheet.createRow(i);
            }
            Row header = sheet.createRow(leadingRows);
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
            }
            int r = leadingRows + 1;
            for (Object[] values : rows) {
                Row row = sheet.createRow(r++);
                for (int i = 0; i < values.length; i++) {
                    if (values[i] == null) {
                        continue;
                    }
                    Cell cell = row.createCell(i);
                    if (values[i] instanceof Number n) {
                        cell.setCellValue(n.doubleValue());
                    } else {
                        cell.setCellValue(String.valueOf(values[i]));
                    }
                }
            }
            wb.write(out);
            return new ByteArrayInputStream(out.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
