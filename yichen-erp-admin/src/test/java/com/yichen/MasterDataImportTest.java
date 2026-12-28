package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.imports.ImportResult;
import com.yichen.base.imports.MasterDataImportService;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.service.CustomerService;
import com.yichen.base.service.SupplierService;
import com.yichen.common.excel.ExcelExporter;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M93 三张主数据 Excel 导入的集成测试（真 PostgreSQL 18 + Flyway，不走 HTTP）。
 *
 * <p>内核逻辑已由 {@link ImportKernelTest} 覆盖，这里只验「真库上的三份 spec」与「模板/端点契约」：
 * 编码翻译、状态强制、整份拒绝、dryRun、模板表头位置、6 个端点的路径与权限码。
 */
class MasterDataImportTest extends PostgresIntegrationTest {

    /**
     * 导入写库靠 {@code MetaObjectHandler} 从 {@link TenantContext} 取 tenant_id 填充，
     * 基类不清这个 ThreadLocal、别的测试类又会 clear，不自己设就会「单独跑绿、与别的类同跑整类红」
     * （症状是 {@code null value in column "tenant_id"}）。
     */
    @BeforeEach
    void setTenant() {
        TenantContext.setTenantId(1L);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static final String[] MATERIAL_HEADERS = {
            "物料编码", "物料名称", "分类", "规格型号", "单位", "采购价", "销售价",
            "安全库存", "采购提前期", "最小起订量", "整箱倍数", "最小生产量", "生产舍入倍数",
            "保质期", "追踪方式", "默认供应商编码", "备注"};

    private static final String[] CUSTOMER_HEADERS = {
            "客户编码", "客户名称", "联系人", "电话", "邮箱", "地址",
            "信用额度", "账期(天)", "超额动作", "逾期阻断(天)", "归属业务员", "备注"};

    private static final String[] SUPPLIER_HEADERS = {
            "供应商编码", "供应商名称", "联系人", "电话", "邮箱", "地址", "账期(天)", "备注"};

    @Autowired
    private MasterDataImportService importService;

    @Autowired
    private BaseMaterialMapper materialMapper;

    @Autowired
    private BaseCustomerMapper customerMapper;

    @Autowired
    private BaseSupplierMapper supplierMapper;

    @Autowired
    private SupplierService supplierService;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private com.yichen.openapi.service.OpenApiQueryService openApiQueryService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ------------------------------------------------------------------ 物料

    @Test
    @DisplayName("物料导入：默认供应商编码翻译成 id、追踪方式中文转代码、数值列按 4 位小数落库")
    void importMaterials() {
        BaseSupplier supplier = new BaseSupplier();
        supplier.setCode("S-IMP-1");
        supplier.setName("鑫达五金厂");
        supplierService.create(supplier);

        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-IMP-1", "六角螺栓", "标准件", "M8x30", "个",
                                "1.25001", "2", "100", "7", "500", "100", "20", "10",
                                "365", "按批次", "S-IMP-1", "导入"},
                        new Object[]{"M-IMP-2", "螺母", null, null, null,
                                null, null, null, null, null, null, null, null, null, null, null, null}));

        assertEquals(2, r.getTotal());
        assertEquals(2, r.getCreated());
        assertEquals(0, r.getFailed());

        BaseMaterial m1 = material("M-IMP-1");
        assertNotNull(m1);
        assertEquals("六角螺栓", m1.getName());
        assertEquals("标准件", m1.getCategory());
        assertEquals("ENABLED", m1.getStatus());
        // 1.25001 按 4 位小数四舍五入 → 1.2500
        assertEquals(new BigDecimal("1.2500"), m1.getPurchasePrice());
        assertEquals(0, new BigDecimal("100").compareTo(m1.getSafetyStock()));
        assertEquals(7, m1.getLeadTimeDays());
        assertEquals(0, new BigDecimal("500").compareTo(m1.getMinOrderQty()), "M114 最小起订量随导入落库");
        assertEquals(0, new BigDecimal("100").compareTo(m1.getOrderMultiple()), "M114 整箱倍数随导入落库");
        assertEquals(0, new BigDecimal("20").compareTo(m1.getMinProductionQty()), "M117 最小生产量随导入落库");
        assertEquals(0, new BigDecimal("10").compareTo(m1.getProductionRounding()), "M117 生产舍入倍数随导入落库");
        assertEquals(365, m1.getShelfLifeDays());
        assertEquals("LOT", m1.getTracking());
        assertEquals(supplier.getId(), m1.getDefaultSupplierId());
        assertNotNull(m1.getTenantId(), "tenant_id 由 MetaObjectHandler 自动填，导入不能绕过");

        BaseMaterial m2 = material("M-IMP-2");
        assertNotNull(m2);
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getPurchasePrice()), "空金额落 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getSafetyStock()), "安全库存空落 0");
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getMinOrderQty()), "最小起订量空落 0 = 不设下限");
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getOrderMultiple()), "整箱倍数空落 0 = 不取整");
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getMinProductionQty()), "最小生产量空落 0 = 不设下限");
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getProductionRounding()), "生产舍入倍数空落 0 = 不取整");
        assertNull(m2.getShelfLifeDays(), "保质期空 = 不按效期管控，落 null");
        assertEquals("NONE", m2.getTracking());
    }

    @Test
    @DisplayName("物料编码已在库里：整份拒绝，一行都不写")
    void existingCodeRejectsWholeFile() {
        BaseSupplier supplier = new BaseSupplier();
        supplier.setCode("S-IMP-2");
        supplier.setName("供应商");
        supplierService.create(supplier);

        BaseMaterial existing = new BaseMaterial();
        existing.setCode("M-DUP-1");
        existing.setName("已有物料");
        materialMapper.insert(existing);

        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-NEW-1", "新物料", null, null, null, null, null, null, null, null, null, null, null, null, null},
                        new Object[]{"M-DUP-1", "撞车物料", null, null, null, null, null, null, null, null, null, null, null, null, null}));

        assertEquals(1, r.getFailed());
        assertEquals(0, r.getCreated());
        assertTrue(r.getErrors().get(0).message().contains("M-DUP-1"));
        assertNull(material("M-NEW-1"), "整份拒绝：合法行也不写");
    }

    @Test
    @DisplayName("默认供应商编码不存在：该行报错，整份不写")
    void unknownSupplierCode() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-IMP-3", "螺栓", null, null, null, null, null, null, null, null, null, null, null, null, null, "S-NOT-EXIST", null}));

        assertEquals(1, r.getFailed());
        assertEquals("默认供应商编码", r.getErrors().get(0).column());
        assertTrue(r.getErrors().get(0).message().contains("S-NOT-EXIST"));
        assertNull(material("M-IMP-3"));
    }

    @Test
    @DisplayName("追踪方式非法值：中文提示列出可选值")
    void invalidTracking() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-IMP-4", "螺栓", null, null, null, null, null, null, null, null, null, null, null, null, "按斤", null, null}));

        assertEquals(1, r.getFailed());
        assertTrue(r.getErrors().get(0).message().contains("按批次"));
        assertNull(material("M-IMP-4"));
    }

    @Test
    @DisplayName("负价：文件合理性检查拦下（手工新建的后端接口不拦，这是导入侧独有的）")
    void negativePrice() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-IMP-5", "螺栓", null, null, null, "-1", null, null, null, null, null, null, null, null, null}));

        assertEquals(1, r.getFailed());
        assertTrue(r.getErrors().stream().anyMatch(e -> e.message().contains("采购价不能为负数")));
        assertNull(material("M-IMP-5"));
    }

    // ------------------------------------------------------------------ 客户

    @Test
    @DisplayName("客户导入：归属业务员按登录名翻译成 id、账期默认 30、超额动作中文转代码")
    void importCustomers() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.CUSTOMER,
                xlsx(CUSTOMER_HEADERS,
                        new Object[]{"C-IMP-1", "南阳天一机械", "张三", "13800000000", "a@b.com", "南阳",
                                "100000", "45", "提示", "15", "admin", "导入"},
                        new Object[]{"C-IMP-2", "无业务员客户", null, null, null, null, null, null, null, null, null, null}));

        assertEquals(2, r.getCreated());

        BaseCustomer c1 = customer("C-IMP-1");
        assertNotNull(c1);
        assertEquals("南阳天一机械", c1.getName());
        assertEquals(0, new BigDecimal("100000").compareTo(c1.getCreditLimit()));
        assertEquals(45, c1.getCreditDays());
        assertEquals("WARN", c1.getCreditCheck());
        assertEquals(15, c1.getCreditOverdueDays());
        assertNotNull(c1.getSalesmanId(), "登录名 admin 应翻译成用户 id");
        assertEquals("ENABLED", c1.getStatus());

        BaseCustomer c2 = customer("C-IMP-2");
        assertEquals(30, c2.getCreditDays(), "账期空 = 30");
        assertEquals("BLOCK", c2.getCreditCheck(), "超额动作空 = 拒绝");
        assertEquals(0, c2.getCreditOverdueDays());
        assertNull(c2.getSalesmanId());
    }

    @Test
    @DisplayName("归属业务员登录名不存在：该行报错")
    void unknownSalesman() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.CUSTOMER,
                xlsx(CUSTOMER_HEADERS,
                        new Object[]{"C-IMP-3", "客户", null, null, null, null, null, null, null, null, "no-such-user", null}));

        assertEquals(1, r.getFailed());
        assertEquals("归属业务员", r.getErrors().get(0).column());
        assertNull(customer("C-IMP-3"));
    }

    @Test
    @DisplayName("账期超范围：由 Service.checkFields 报（与手工新建同一段代码）")
    void creditDaysOutOfRange() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.CUSTOMER,
                xlsx(CUSTOMER_HEADERS,
                        new Object[]{"C-IMP-4", "客户", null, null, null, null, null, "400", null, null, null, null}));

        assertEquals(1, r.getFailed());
        assertTrue(r.getErrors().stream().anyMatch(e -> e.message().contains("账期天数必须在 0~365")));
    }

    // ------------------------------------------------------------------ 供应商

    @Test
    @DisplayName("供应商导入：8 列、账期默认 30")
    void importSuppliers() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.SUPPLIER,
                xlsx(SUPPLIER_HEADERS,
                        new Object[]{"S-IMP-9", "鑫达五金厂", "李四", "13900000000", "l@b.com", "南阳", "60", "导入"},
                        new Object[]{"S-IMP-10", "无账期供应商", null, null, null, null, null, null}));

        assertEquals(2, r.getCreated());
        BaseSupplier s1 = supplierMapper.selectOne(new LambdaQueryWrapper<BaseSupplier>()
                .eq(BaseSupplier::getCode, "S-IMP-9"));
        assertNotNull(s1);
        assertEquals(60, s1.getCreditDays());
        BaseSupplier s2 = supplierMapper.selectOne(new LambdaQueryWrapper<BaseSupplier>()
                .eq(BaseSupplier::getCode, "S-IMP-10"));
        assertEquals(30, s2.getCreditDays());
    }

    // ------------------------------------------------------------------ dryRun

    @Test
    @DisplayName("dryRun：算出预计行数但一行不落库（且照样能报「编码已存在」）")
    void dryRunWritesNothing() {
        BaseMaterial existing = new BaseMaterial();
        existing.setCode("M-DRY-1");
        existing.setName("已有");
        materialMapper.insert(existing);

        ImportResult ok = importService.preview(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-DRY-2", "新", null, null, null, null, null, null, null, null, null, null, null, null, null}));
        assertTrue(ok.isDryRun());
        assertEquals(1, ok.getWillCreate());
        assertEquals(0, ok.getCreated());
        assertNull(material("M-DRY-2"));

        ImportResult dup = importService.preview(MasterDataImportService.Kind.MATERIAL,
                xlsx(MATERIAL_HEADERS,
                        new Object[]{"M-DRY-1", "撞车", null, null, null, null, null, null, null, null, null, null, null, null, null}));
        assertEquals(1, dup.getFailed(), "dryRun 也必须能报出「编码已存在」");
    }

    // ------------------------------------------------------------------ 模板

    @Test
    @DisplayName("模板：两个 sheet，数据 sheet 第一行就是表头（不能有标题行，否则导入读不到表头）")
    void templateUrlSheetStartsWithHeader() {
        byte[] bytes = importService.template(MasterDataImportService.Kind.MATERIAL).getBody();
        assertNotNull(bytes);

        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            Sheet data = wb.getSheetAt(0);
            assertEquals("数据", data.getSheetName());
            Row first = data.getRow(0);
            assertNotNull(first, "数据 sheet 必须从第 1 行就是表头");
            assertEquals("物料编码", first.getCell(0).getStringCellValue());
            assertEquals(17, first.getLastCellNum(), "17 列与设计 §5.1 一致（M114 加采购两参、M117 加生产两参）");
            assertNull(data.getRow(1), "数据 sheet 不放示例行（示例会被人当数据导进来）");

            Sheet guide = wb.getSheetAt(1);
            assertEquals("填写说明", guide.getSheetName());
            // 说明 sheet = 标题 + 2 行 note + 表头 + 17 行说明；从「列名」那行往下数才是数据行
            assertEquals(17, countRowsAfterGuideHeader(guide));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("模板：三张主数据的列数与设计一致（17 / 12 / 8）")
    void templateColumnCounts() {
        assertEquals(17, headerCount(MasterDataImportService.Kind.MATERIAL));
        assertEquals(12, headerCount(MasterDataImportService.Kind.CUSTOMER));
        assertEquals(8, headerCount(MasterDataImportService.Kind.SUPPLIER));
    }

    // ------------------------------------------------------------------ D17 增量同步排序

    @Test
    @DisplayName("D17 开放平台增量：同一毫秒写入的多行必须按 id 二级排序，翻页不重不丢")
    void incrementSyncStableOrder() {
        for (int i = 0; i < 5; i++) {
            BaseMaterial m = new BaseMaterial();
            m.setCode("M-ORD-" + i);
            m.setName("排序物料" + i);
            materialMapper.insert(m);
        }
        // 5 行同一毫秒：只按 updated_time 排序时数据库不保证顺序，翻页会漂
        jdbcTemplate.update("UPDATE base_material SET updated_time = ? WHERE code LIKE 'M-ORD-%'",
                Timestamp.valueOf("2026-01-01 10:00:00"));

        LocalDateTime after = LocalDateTime.of(2026, 1, 1, 9, 59, 59);
        List<Long> ids = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            openApiQueryService.materials(page, 2, null, after).getRecords()
                    .forEach(m -> ids.add(m.getId()));
        }

        assertEquals(5, ids.size(), "5 行应全部翻到");
        assertEquals(5, new HashSet<>(ids).size(), "同一毫秒的行在翻页中不能重复也不能丢");
        List<Long> sorted = new ArrayList<>(ids);
        Collections.sort(sorted);
        assertEquals(sorted, ids, "同毫秒内必须按雪花 id 升序，翻页才稳定");
    }

    // ------------------------------------------------------------------ 端点契约

    @Test
    @DisplayName("六个端点的路径、方法与权限码逐字对齐设计 §6")
    void endpointsContract() throws Exception {
        assertEndpoint("com.yichen.base.controller.BaseMaterialController",
                "importTemplate", "/import-template", "base:material:import", true);
        assertEndpoint("com.yichen.base.controller.BaseMaterialController",
                "importData", "/import", "base:material:import", false);
        assertEndpoint("com.yichen.base.controller.BaseCustomerController",
                "importTemplate", "/import-template", "base:customer:import", true);
        assertEndpoint("com.yichen.base.controller.BaseCustomerController",
                "importData", "/import", "base:customer:import", false);
        assertEndpoint("com.yichen.base.controller.BaseSupplierController",
                "importTemplate", "/import-template", "base:supplier:import", true);
        assertEndpoint("com.yichen.base.controller.BaseSupplierController",
                "importData", "/import", "base:supplier:import", false);
    }

    // ------------------------------------------------------------------ 工具

    private static void assertEndpoint(String className, String methodName, String path,
                                       String permission, boolean get) throws Exception {
        Class<?> clazz = Class.forName(className);
        Method method = get
                ? clazz.getMethod(methodName)
                : clazz.getMethod(methodName, MultipartFile.class, boolean.class);

        if (get) {
            GetMapping mapping = method.getAnnotation(GetMapping.class);
            assertNotNull(mapping, methodName + " 应有 @GetMapping");
            assertEquals(List.of(path), List.of(mapping.value()));
        } else {
            PostMapping mapping = method.getAnnotation(PostMapping.class);
            assertNotNull(mapping, methodName + " 应有 @PostMapping");
            assertEquals(List.of(path), List.of(mapping.value()));
        }

        PreAuthorize pre = method.getAnnotation(PreAuthorize.class);
        assertNotNull(pre, methodName + " 应有 @PreAuthorize");
        assertEquals("hasAuthority('" + permission + "')", pre.value());
    }

    private BaseMaterial material(String code) {
        return materialMapper.selectOne(new LambdaQueryWrapper<BaseMaterial>().eq(BaseMaterial::getCode, code));
    }

    private BaseCustomer customer(String code) {
        return customerMapper.selectOne(new LambdaQueryWrapper<BaseCustomer>().eq(BaseCustomer::getCode, code));
    }

    private int headerCount(MasterDataImportService.Kind kind) {
        byte[] bytes = importService.template(kind).getBody();
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            return wb.getSheetAt(0).getRow(0).getLastCellNum();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 说明 sheet：找到表头行（第一格「列名」），数它下面有几行说明 */
    private static int countRowsAfterGuideHeader(Sheet sheet) {
        int headerRow = -1;
        for (int i = sheet.getFirstRowNum(); i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row != null && row.getCell(0) != null && "列名".equals(row.getCell(0).getStringCellValue())) {
                headerRow = i;
                break;
            }
        }
        assertTrue(headerRow >= 0, "说明 sheet 必须有「列名」表头行");
        int count = 0;
        for (int i = headerRow + 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row != null && row.getCell(0) != null && !row.getCell(0).getStringCellValue().isBlank()) {
                count++;
            }
        }
        return count;
    }

    @SafeVarargs
    private static ByteArrayInputStream xlsx(String[] headers, Object[]... rows) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("数据");
            Row header = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
            }
            int r = 1;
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
