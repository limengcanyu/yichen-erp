package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.imports.ImportResult;
import com.yichen.base.imports.MasterDataImportService;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.service.MaterialService;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenPage;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.support.PostgresIntegrationTest;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M114 物料采购批量参数（最小起订量 + 整箱倍数），设计见 docs/material-purchase-lot-design.md。
 *
 * <p>三条不变量：
 * <ol>
 *   <li>两列都是 {@code NOT NULL DEFAULT 0}：{@code 0 = 不约束}，不存在「未知」，开放平台不会回 null；</li>
 *   <li>只拦负数，不拦「倍数 &lt; MOQ」；更新路径也不能绕过（但 code 被置空，不能整体走 checkFields）；</li>
 *   <li>老前端不带这两个字段提交时，库里原值不能被清掉（{@code updateById} 跳 null，坑 61 家族）。</li>
 * </ol>
 */
class MaterialPurchaseLotTest extends PostgresIntegrationTest {

    private static final String[] HEADERS = {
            "物料编码", "物料名称", "分类", "规格型号", "单位", "采购价", "销售价",
            "安全库存", "采购提前期", "最小起订量", "整箱倍数", "最小生产量", "生产舍入倍数",
            "保质期", "追踪方式", "默认供应商编码", "备注"};

    @Autowired private MaterialService materialService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private MasterDataImportService importService;
    @Autowired private OpenApiQueryService queryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        clean();
    }

    @AfterEach
    void tearDown() {
        clean();
        TenantContext.clear();
    }

    private void clean() {
        materialMapper.delete(new LambdaQueryWrapper<BaseMaterial>()
                .likeRight(BaseMaterial::getCode, "M-LOT-"));
    }

    // ------------------------------------------------------------------ T1~T4 新建与校验

    @Test
    @DisplayName("T1 新建不传两个批量参数：落库与读回都是 0（不是 null）")
    void t1DefaultsToZero() {
        BaseMaterial m = new BaseMaterial();
        m.setCode("M-LOT-001");
        m.setName("默认批量物料");
        materialService.create(m);

        BaseMaterial db = byCode("M-LOT-001");
        assertNotNull(db.getMinOrderQty(), "最小起订量不能是 null：0 = 不设下限");
        assertNotNull(db.getOrderMultiple(), "整箱倍数不能是 null：0 = 不取整");
        assertEquals(0, BigDecimal.ZERO.compareTo(db.getMinOrderQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(db.getOrderMultiple()));
    }

    @Test
    @DisplayName("T2 最小起订量为负：10001，消息点名该字段")
    void t2NegativeMinOrderQty() {
        BaseMaterial m = material("M-LOT-002", "-1", "100");
        BusinessException e = assertThrows(BusinessException.class, () -> materialService.create(m));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("最小起订量"), e.getMessage());
    }

    @Test
    @DisplayName("T3 整箱倍数为负（含小数）：10001，消息点名该字段")
    void t3NegativeOrderMultiple() {
        BaseMaterial m = material("M-LOT-003", "500", "-0.5");
        BusinessException e = assertThrows(BusinessException.class, () -> materialService.create(m));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("整箱倍数"), e.getMessage());
    }

    @Test
    @DisplayName("T4 正常值 500 / 100：创建后读回一致，分页列表也带出 4 位小数")
    void t4RoundTrip() {
        materialService.create(material("M-LOT-004", "500", "100.0000"));

        BaseMaterial db = byCode("M-LOT-004");
        assertEquals(0, new BigDecimal("500").compareTo(db.getMinOrderQty()));
        assertEquals(0, new BigDecimal("100").compareTo(db.getOrderMultiple()));

        BaseMaterial fromPage = materialService.page(1, 50, "M-LOT-004", null).getRecords().stream()
                .filter(x -> "M-LOT-004".equals(x.getCode()))
                .findFirst().orElseThrow(() -> new AssertionError("分页没带出该物料"));
        assertEquals(0, new BigDecimal("500").compareTo(fromPage.getMinOrderQty()), "分页也要带出最小起订量");
        assertEquals(0, new BigDecimal("100").compareTo(fromPage.getOrderMultiple()), "分页也要带出整箱倍数");
    }

    @Test
    @DisplayName("T4b 倍数小于 MOQ 是合法配置（500 起订、按 100 的倍数），不能拦")
    void t4bMultipleSmallerThanMoqAllowed() {
        assertDoesNotThrow(() -> materialService.create(material("M-LOT-005", "500", "100")));
        assertEquals(0, new BigDecimal("500").compareTo(byCode("M-LOT-005").getMinOrderQty()));
    }

    // ------------------------------------------------------------------ T5~T6 导入

    @Test
    @DisplayName("T5 导入 17 列：四列批量参数正确落库（M117 加生产两参）")
    void t5ImportColumns() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(HEADERS, new Object[]{"M-LOT-101", "导入批量物料", null, null, "个",
                        null, null, null, null, "500", "100", "20", "10", null, null, null, null}));

        assertEquals(1, r.getCreated(), String.valueOf(r.getErrors()));
        assertEquals(0, r.getFailed(), "导入失败：" + r.getErrors());

        BaseMaterial db = byCode("M-LOT-101");
        assertEquals(0, new BigDecimal("500").compareTo(db.getMinOrderQty()));
        assertEquals(0, new BigDecimal("100").compareTo(db.getOrderMultiple()));
        assertEquals(0, new BigDecimal("20").compareTo(db.getMinProductionQty()));
        assertEquals(0, new BigDecimal("10").compareTo(db.getProductionRounding()));
    }

    @Test
    @DisplayName("T6 导入整箱倍数填负数：该行报错、定位到列，整份拒绝（好行也不写）")
    void t6ImportNegative() {
        ImportResult r = importService.commit(MasterDataImportService.Kind.MATERIAL,
                xlsx(HEADERS,
                        new Object[]{"M-LOT-102", "坏行", null, null, "个", null, null, null, null, "500", "-100", null, null, null, null, null, null},
                        new Object[]{"M-LOT-103", "好行", null, null, "个", null, null, null, null, "500", "100", null, null, null, null, null, null}));

        // 导入内核是「整份拒绝」（M93 D7）：有一行错就一行都不写，不存在「一半进一半没进」
        assertEquals(1, r.getFailed());
        assertEquals(0, r.getCreated(), "整份拒绝：坏行让整份都不落库");
        // column 可能是 null（整行性问题），display() 会把行号/列名/原因拼起来，两种来源都认
        assertTrue(r.getErrors().get(0).display().contains("整箱倍数"), r.getErrors().get(0).display());
        assertNull(byCodeOrNull("M-LOT-102"), "坏行不能落库");
        assertNull(byCodeOrNull("M-LOT-103"), "整份拒绝，好行也不落库");
    }

    // ------------------------------------------------------------------ T7 开放接口

    @Test
    @DisplayName("T7 开放平台物料接口返回两个新字段（MES 同步可见，不能是 null）")
    void t7OpenApiExposes() {
        materialService.create(material("M-LOT-201", "500", "100"));

        OpenPage<BaseMaterial> page = queryService.materials(1, 200, "M-LOT-201", null);
        BaseMaterial m = page.getRecords().stream()
                .filter(x -> "M-LOT-201".equals(x.getCode()))
                .findFirst().orElseThrow(() -> new AssertionError("物料未出现在开放接口结果里"));
        assertNotNull(m.getMinOrderQty(), "开放接口不能回 null，否则 MES 侧「0 = 不约束」的口径会分叉");
        assertEquals(0, new BigDecimal("500").compareTo(m.getMinOrderQty()));
        assertEquals(0, new BigDecimal("100").compareTo(m.getOrderMultiple()));
    }

    // ------------------------------------------------------------------ T8~T9 更新路径

    @Test
    @DisplayName("T8 更新时不带这两个字段（老前端）：库里原值不能被清掉")
    void t8UpdateWithoutFieldsKeepsValues() {
        materialService.create(material("M-LOT-301", "500", "100"));

        BaseMaterial patch = new BaseMaterial();
        patch.setName("改了名字");
        materialService.update(byCode("M-LOT-301").getId(), patch);

        BaseMaterial db = byCode("M-LOT-301");
        assertEquals("改了名字", db.getName());
        assertEquals(0, new BigDecimal("500").compareTo(db.getMinOrderQty()), "updateById 跳 null，老前端不能把 MOQ 清掉");
        assertEquals(0, new BigDecimal("100").compareTo(db.getOrderMultiple()), "整箱倍数同理");
    }

    @Test
    @DisplayName("T9 显式传 0 更新：能写进去（跳过 null ≠ 跳过 0）")
    void t9UpdateExplicitZero() {
        materialService.create(material("M-LOT-302", "500", "100"));

        BaseMaterial patch = new BaseMaterial();
        patch.setMinOrderQty(BigDecimal.ZERO);
        patch.setOrderMultiple(BigDecimal.ZERO);
        materialService.update(byCode("M-LOT-302").getId(), patch);

        BaseMaterial db = byCode("M-LOT-302");
        assertEquals(0, BigDecimal.ZERO.compareTo(db.getMinOrderQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(db.getOrderMultiple()));
    }

    @Test
    @DisplayName("T10 更新时传负数同样拦下（更新路径不能绕过校验）")
    void t10UpdateRejectsNegative() {
        materialService.create(material("M-LOT-303", "500", "100"));
        Long id = byCode("M-LOT-303").getId();

        BaseMaterial patch = new BaseMaterial();
        patch.setOrderMultiple(new BigDecimal("-1"));
        BusinessException e = assertThrows(BusinessException.class, () -> materialService.update(id, patch));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("整箱倍数"), e.getMessage());
        assertEquals(0, new BigDecimal("100").compareTo(byCode("M-LOT-303").getOrderMultiple()), "异常后原值不能变");
    }

    // ------------------------------------------------------------------ helpers

    private BaseMaterial material(String code, String moc, String multiple) {
        BaseMaterial m = new BaseMaterial();
        m.setCode(code);
        m.setName("批量物料 " + code);
        m.setUnit("个");
        m.setMinOrderQty(new BigDecimal(moc));
        m.setOrderMultiple(new BigDecimal(multiple));
        return m;
    }

    private BaseMaterial byCode(String code) {
        BaseMaterial m = byCodeOrNull(code);
        assertNotNull(m, "物料未落库：" + code);
        return m;
    }

    private BaseMaterial byCodeOrNull(String code) {
        return materialMapper.selectList(new LambdaQueryWrapper<BaseMaterial>()
                        .eq(BaseMaterial::getCode, code))
                .stream().findFirst().orElse(null);
    }

    private ByteArrayInputStream xlsx(String[] headers, Object[]... rows) {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("数据");
            Row head = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                head.createCell(i).setCellValue(headers[i]);
            }
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r + 1);
                Object[] values = rows[r];
                for (int c = 0; c < values.length; c++) {
                    if (values[c] == null) {
                        continue;
                    }
                    row.createCell(c).setCellValue(String.valueOf(values[c]));
                }
            }
            wb.write(out);
            return new ByteArrayInputStream(out.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
