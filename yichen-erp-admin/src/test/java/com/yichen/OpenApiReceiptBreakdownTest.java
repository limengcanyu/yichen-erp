package com.yichen;

import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.ReceiptBreakdownView;
import com.yichen.openapi.service.OpenApiReceiptBreakdownService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M125 完工入库分项完整性（只读）。
 *
 * <p>要锁住的事实：</p>
 * <ol>
 *   <li>判据必须与生产成本报表的 {@code RECEIPT_UNSPLIT} <b>严格同口径</b>——三列全 NULL 才算未拆。
 *       只判 materials 一列会把「只有人工费用、材料为 0」的完工误报成未拆；</li>
 *   <li>同一工单逐件入库有多行时按行计数（报表的笔数就是行数），不能「按工单算 1 笔」；</li>
 *   <li>只认 {@code MES_IN} + {@code MES_WORK_ORDER}——退料入库（{@code MES_ISSUE} 方向的 +）与
 *       普通采购入库不能混进来，否则「缺分项」的金额会被别的业务放大。</li>
 * </ol>
 */
class OpenApiReceiptBreakdownTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 885101L;
    private static final Long WAREHOUSE = 885102L;
    private static final long BASE_ID = 885100000L;

    @Autowired private OpenApiReceiptBreakdownService service;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        TenantContext.clear();
    }

    @Test
    @DisplayName("N1 有分项的完工单：unsplitCount=0，receiptAmount=Σcost_amount")
    void splitReceiptHasNoUnsplit() {
        row(BASE_ID + 1, "WO-A", "MES_IN", "MES_WORK_ORDER", "100.0000",
                "60.0000", "30.0000", "10.0000");
        row(BASE_ID + 2, "WO-A", "MES_IN", "MES_WORK_ORDER", "50.0000",
                "30.0000", "15.0000", "5.0000");

        ReceiptBreakdownView view = one("WO-A");

        assertEquals(2, view.getReceiptCount());
        assertEquals(0, view.getUnsplitCount());
        assertEquals(0, view.getUnsplitAmount().compareTo(BigDecimal.ZERO));
        assertEquals(0, view.getReceiptAmount().compareTo(new BigDecimal("150")));
    }

    @Test
    @DisplayName("N2 无分项的完工单：unsplitCount=行数，unsplitAmount=Σcost_amount")
    void unsplitReceiptCountsLinesAndAmount() {
        row(BASE_ID + 3, "WO-B", "MES_IN", "MES_WORK_ORDER", "100.0000", null, null, null);
        row(BASE_ID + 4, "WO-B", "MES_IN", "MES_WORK_ORDER", "20.0000", null, null, null);

        ReceiptBreakdownView view = one("WO-B");

        assertEquals(2, view.getReceiptCount());
        assertEquals(2, view.getUnsplitCount());
        assertEquals(0, view.getUnsplitAmount().compareTo(new BigDecimal("120")));
        assertEquals(0, view.getReceiptAmount().compareTo(new BigDecimal("120")));
    }

    @Test
    @DisplayName("N3 同一工单多次入库：按行计数，不合并成 1 笔")
    void multipleReceiptsCountedPerLine() {
        for (int i = 0; i < 3; i++) {
            row(BASE_ID + 10 + i, "WO-C", "MES_IN", "MES_WORK_ORDER", "10.0000", null, null, null);
        }

        ReceiptBreakdownView view = one("WO-C");

        assertEquals(3, view.getReceiptCount());
        assertEquals(3, view.getUnsplitCount());
    }

    @Test
    @DisplayName("N4 不传工单号：返回空数组，不扫全库")
    void emptyRequestReturnsEmpty() {
        row(BASE_ID + 20, "WO-D", "MES_IN", "MES_WORK_ORDER", "100.0000", null, null, null);

        assertTrue(service.breakdowns(List.of()).isEmpty());
        assertTrue(service.breakdowns(null).isEmpty());
    }

    @Test
    @DisplayName("N5 工单不存在：返回 receiptCount=0 的行，不抛错")
    void unknownWorkOrderReturnsZeroRow() {
        ReceiptBreakdownView view = one("WO-NOT-EXIST");

        assertEquals(0, view.getReceiptCount());
        assertEquals(0, view.getUnsplitCount());
        assertEquals(0, view.getReceiptAmount().compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("N6 已逻辑删除的流水不计入；非 MES_WORK_ORDER 的入库不混进来")
    void deletedAndOtherBizTypeIgnored() {
        row(BASE_ID + 30, "WO-E", "MES_IN", "MES_WORK_ORDER", "100.0000", null, null, null);
        // 逻辑删除
        row(BASE_ID + 31, "WO-E", "MES_IN", "MES_WORK_ORDER", "999.0000", null, null, null);
        jdbc.update("UPDATE inv_transaction SET deleted = true WHERE id = ?", BASE_ID + 31);
        // 别的业务类型（采购入库），同样是 MES_IN 但 biz_type 不同
        row(BASE_ID + 32, "WO-E", "MES_IN", "PURCHASE_RECEIVE", "888.0000", null, null, null);

        ReceiptBreakdownView view = one("WO-E");

        assertEquals(1, view.getReceiptCount());
        assertEquals(1, view.getUnsplitCount());
        assertEquals(0, view.getUnsplitAmount().compareTo(new BigDecimal("100")));
    }

    @Test
    @DisplayName("N7 只有人工/费用、材料为空：不算未拆（与报表 RECEIPT_UNSPLIT 严格同口径）")
    void materialNullButFeePresentIsNotUnsplit() {
        // 报表判据是三列全 NULL，只判 material 一列会把这类完工误报成「缺材料分项」
        row(BASE_ID + 40, "WO-F", "MES_IN", "MES_WORK_ORDER", "80.0000", null, "60.0000", "20.0000");

        ReceiptBreakdownView view = one("WO-F");

        assertEquals(1, view.getReceiptCount());
        assertEquals(0, view.getUnsplitCount());
        assertEquals(0, view.getUnsplitAmount().compareTo(BigDecimal.ZERO));
    }

    private ReceiptBreakdownView one(String workOrderNo) {
        List<ReceiptBreakdownView> rows = service.breakdowns(List.of(workOrderNo));
        assertEquals(1, rows.size());
        return rows.get(0);
    }

    private void row(long id, String bizNo, String transType, String bizType, String costAmount,
                     String material, String labor, String overhead) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, version, material_id, warehouse_id, trans_type, "
                        + "biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, trans_time, "
                        + "material_cost_amount, labor_cost_amount, overhead_cost_amount, deleted, created_time) "
                        + "VALUES (?, 1, 0, ?, ?, ?, ?, ?, ?, ?, ?, 0, now(), ?, ?, ?, false, now())",
                id, MATERIAL, WAREHOUSE, transType, bizType, id, bizNo,
                new BigDecimal("1"), new BigDecimal(costAmount),
                material == null ? null : new BigDecimal(material),
                labor == null ? null : new BigDecimal(labor),
                overhead == null ? null : new BigDecimal(overhead));
    }
}
