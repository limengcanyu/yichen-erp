package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenPage;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M24-D 物料安全库存（SAP MARC-EISBE）：真值在 ERP，随物料增量同步给 MES 算净需求。
 *
 * <p>口径：DDL 是 {@code NOT NULL DEFAULT 0}，所以「没有安全库存」= 0，不存在未知；
 * 开放平台物料接口直接返回实体，字段自动透出——但不能静默变成 null，
 * 那会让 MES 侧的 `safetyStockQty` 从 0 变成未知（口径分叉）。
 */
class MaterialSafetyStockTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_ID = 880950L;

    @Autowired
    private OpenApiQueryService queryService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM base_material WHERE id = ?", MATERIAL_ID);
        jdbc.update("INSERT INTO base_material (id, tenant_id, code, name, unit, status) "
                + "VALUES (?, 1, 'MAT-SS-001', '安全库存物料', 'PCS', 'ENABLED')", MATERIAL_ID);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM base_material WHERE id = ?", MATERIAL_ID);
        TenantContext.clear();
    }

    @Test
    @DisplayName("未设置安全库存时接口回 0（不是 null）")
    void defaultsToZero() {
        BaseMaterial m = find(MATERIAL_ID);
        assertNotNull(m.getSafetyStock(), "安全库存不能是 null：0 = 不设，未知语义在 MES 侧不存在");
        assertEquals(0, BigDecimal.ZERO.compareTo(m.getSafetyStock()));
    }

    @Test
    @DisplayName("设置安全库存 50 后接口回 50，四位小数精度不丢")
    void exposesSafetyStock() {
        jdbc.update("UPDATE base_material SET safety_stock = ? WHERE id = ?",
                new BigDecimal("50.0000"), MATERIAL_ID);
        BaseMaterial m = find(MATERIAL_ID);
        assertEquals(0, new BigDecimal("50").compareTo(m.getSafetyStock()));

        jdbc.update("UPDATE base_material SET safety_stock = ? WHERE id = ?",
                new BigDecimal("12.3456"), MATERIAL_ID);
        m = find(MATERIAL_ID);
        assertEquals(0, new BigDecimal("12.3456").compareTo(m.getSafetyStock()), "DECIMAL(18,4) 不能截成整数");
    }

    private BaseMaterial find(Long id) {
        OpenPage<BaseMaterial> page = queryService.materials(1, 200, "MAT-SS-001", null);
        return page.getRecords().stream()
                .filter(m -> id.equals(m.getId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("物料未出现在开放接口结果里"));
    }
}
