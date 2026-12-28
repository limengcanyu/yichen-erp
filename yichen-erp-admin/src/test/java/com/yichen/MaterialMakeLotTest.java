package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.service.MaterialService;
import com.yichen.common.BusinessException;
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
 * M117 物料生产批量参数（最小生产量 + 生产舍入倍数），设计见 docs/mrp-make-lot-sizing-design.md。
 *
 * <p>三条不变量：
 * <ol>
 *   <li>两列都是 {@code NOT NULL DEFAULT 0}：{@code 0 = 不约束}，开放平台不会回 null（MES 侧「0 = 不约束」口径才成立）；</li>
 *   <li>只拦负数；与采购两参（M114）互不校验——起订 500 与生产最小 20 同时存在是正常业务；</li>
 *   <li>改生产两参不能动采购两参（两套字段各管一边，M117 D1）。</li>
 * </ol>
 */
class MaterialMakeLotTest extends PostgresIntegrationTest {

    @Autowired private MaterialService materialService;
    @Autowired private BaseMaterialMapper materialMapper;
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
                .likeRight(BaseMaterial::getCode, "M-MKL-"));
    }

    // ------------------------------------------------------------------ 默认值与校验

    @Test
    @DisplayName("T1 新建不传生产两参：落库与读回都是 0（不是 null）")
    void t1DefaultsToZero() {
        BaseMaterial m = new BaseMaterial();
        m.setCode("M-MKL-001");
        m.setName("默认生产批量物料");
        materialService.create(m);

        BaseMaterial db = byCode("M-MKL-001");
        assertNotNull(db.getMinProductionQty(), "最小生产量不能是 null：0 = 不设下限");
        assertNotNull(db.getProductionRounding(), "生产舍入倍数不能是 null：0 = 不取整");
        assertEquals(0, BigDecimal.ZERO.compareTo(db.getMinProductionQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(db.getProductionRounding()));
    }

    @Test
    @DisplayName("T2 最小生产量为负：10001，消息点名该字段")
    void t2NegativeMinProduction() {
        BaseMaterial m = material("M-MKL-002");
        m.setMinProductionQty(new BigDecimal("-1"));
        BusinessException e = assertThrows(BusinessException.class, () -> materialService.create(m));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("最小生产量"), e.getMessage());
    }

    @Test
    @DisplayName("T3 生产舍入倍数为负（含小数）：10001，消息点名该字段")
    void t3NegativeRounding() {
        BaseMaterial m = material("M-MKL-003");
        m.setProductionRounding(new BigDecimal("-0.5"));
        BusinessException e = assertThrows(BusinessException.class, () -> materialService.create(m));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains("生产舍入倍数"), e.getMessage());
    }

    @Test
    @DisplayName("T4 正常值 20 / 10：创建后读回一致，分页列表也带出")
    void t4RoundTrip() {
        BaseMaterial m = material("M-MKL-004");
        m.setMinProductionQty(new BigDecimal("20"));
        m.setProductionRounding(new BigDecimal("10.0000"));
        materialService.create(m);

        BaseMaterial db = byCode("M-MKL-004");
        assertEquals(0, new BigDecimal("20").compareTo(db.getMinProductionQty()));
        assertEquals(0, new BigDecimal("10").compareTo(db.getProductionRounding()));

        BaseMaterial fromPage = materialService.page(1, 50, "M-MKL-004", null).getRecords().stream()
                .filter(x -> "M-MKL-004".equals(x.getCode()))
                .findFirst().orElseThrow(() -> new AssertionError("分页没带出该物料"));
        assertEquals(0, new BigDecimal("20").compareTo(fromPage.getMinProductionQty()), "分页也要带出最小生产量");
        assertEquals(0, new BigDecimal("10").compareTo(fromPage.getProductionRounding()), "分页也要带出生产舍入倍数");
    }

    @Test
    @DisplayName("T5 只设最小生产量、不设舍入（或反之）都合法：这是一个参数的两个维度，不强制成对")
    void t5PartialConfigAllowed() {
        BaseMaterial onlyMin = material("M-MKL-005");
        onlyMin.setMinProductionQty(new BigDecimal("60"));
        assertDoesNotThrow(() -> materialService.create(onlyMin));

        BaseMaterial onlyRound = material("M-MKL-006");
        onlyRound.setProductionRounding(new BigDecimal("10"));
        assertDoesNotThrow(() -> materialService.create(onlyRound));

        assertEquals(0, BigDecimal.ZERO.compareTo(byCode("M-MKL-005").getProductionRounding()));
        assertEquals(0, BigDecimal.ZERO.compareTo(byCode("M-MKL-006").getMinProductionQty()));
    }

    // ------------------------------------------------------------------ 更新路径

    @Test
    @DisplayName("T6 更新不带生产两参（老前端）：库里原值不能被清掉；显式传 0 能写进去")
    void t6UpdateSemantics() {
        BaseMaterial m = material("M-MKL-007");
        m.setMinProductionQty(new BigDecimal("60"));
        m.setProductionRounding(new BigDecimal("10"));
        materialService.create(m);
        Long id = byCode("M-MKL-007").getId();

        BaseMaterial patch = new BaseMaterial();
        patch.setName("改了名字");
        materialService.update(id, patch);
        BaseMaterial afterPatch = byCode("M-MKL-007");
        assertEquals("改了名字", afterPatch.getName());
        assertEquals(0, new BigDecimal("60").compareTo(afterPatch.getMinProductionQty()),
                "updateById 跳 null，老前端不能把最小生产量清掉");
        assertEquals(0, new BigDecimal("10").compareTo(afterPatch.getProductionRounding()));

        BaseMaterial zero = new BaseMaterial();
        zero.setMinProductionQty(BigDecimal.ZERO);
        zero.setProductionRounding(BigDecimal.ZERO);
        materialService.update(id, zero);
        BaseMaterial afterZero = byCode("M-MKL-007");
        assertEquals(0, BigDecimal.ZERO.compareTo(afterZero.getMinProductionQty()), "显式 0 要能写进去");
        assertEquals(0, BigDecimal.ZERO.compareTo(afterZero.getProductionRounding()));
    }

    @Test
    @DisplayName("T7 开放平台接口返回生产两参（MES 同步可见，不能是 null）")
    void t7OpenApiExposes() {
        BaseMaterial m = material("M-MKL-008");
        m.setMinProductionQty(new BigDecimal("20"));
        m.setProductionRounding(new BigDecimal("10"));
        materialService.create(m);

        OpenPage<BaseMaterial> page = queryService.materials(1, 200, "M-MKL-008", null);
        BaseMaterial hit = page.getRecords().stream()
                .filter(x -> "M-MKL-008".equals(x.getCode()))
                .findFirst().orElseThrow(() -> new AssertionError("物料未出现在开放接口结果里"));
        assertNotNull(hit.getMinProductionQty(), "开放接口不能回 null，否则 MES 侧「0 = 不约束」的口径会分叉");
        assertEquals(0, new BigDecimal("20").compareTo(hit.getMinProductionQty()));
        assertEquals(0, new BigDecimal("10").compareTo(hit.getProductionRounding()));
    }

    @Test
    @DisplayName("T8 四参并存：改生产两参不动采购两参（两套字段各管一边）")
    void t8PurchaseUnaffected() {
        BaseMaterial m = material("M-MKL-009");
        m.setMinOrderQty(new BigDecimal("500"));
        m.setOrderMultiple(new BigDecimal("300"));
        m.setMinProductionQty(new BigDecimal("20"));
        m.setProductionRounding(new BigDecimal("10"));
        materialService.create(m);

        BaseMaterial patch = new BaseMaterial();
        patch.setMinProductionQty(new BigDecimal("60"));
        patch.setProductionRounding(new BigDecimal("5"));
        materialService.update(byCode("M-MKL-009").getId(), patch);

        BaseMaterial db = byCode("M-MKL-009");
        assertEquals(0, new BigDecimal("60").compareTo(db.getMinProductionQty()));
        assertEquals(0, new BigDecimal("5").compareTo(db.getProductionRounding()));
        assertEquals(0, new BigDecimal("500").compareTo(db.getMinOrderQty()), "采购起订量不能被生产侧更新带跑");
        assertEquals(0, new BigDecimal("300").compareTo(db.getOrderMultiple()), "整箱倍数同理");
    }

    // ------------------------------------------------------------------ helpers

    /** 只设 code/name/unit 的骨架：生产两参由各用例自己设，避免「忘了设」被默认值掩盖 */
    private BaseMaterial material(String code) {
        BaseMaterial m = new BaseMaterial();
        m.setCode(code);
        m.setName("生产批量物料 " + code);
        m.setUnit("个");
        return m;
    }

    private BaseMaterial byCode(String code) {
        BaseMaterial m = materialMapper.selectList(new LambdaQueryWrapper<BaseMaterial>()
                        .eq(BaseMaterial::getCode, code))
                .stream().findFirst().orElse(null);
        assertNotNull(m, "物料未落库：" + code);
        return m;
    }
}
