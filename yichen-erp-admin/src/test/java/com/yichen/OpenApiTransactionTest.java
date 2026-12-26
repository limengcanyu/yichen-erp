package com.yichen;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.OpenApiTransactionView;
import com.yichen.openapi.service.OpenApiTransactionService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M106 按业务单号反查库存流水（MES 对账用）。
 *
 * <p>三条口径要锁死：
 * <ol>
 *   <li>只返回 MES 生产流水（入库 {@code MES_WORK_ORDER} / 出库 {@code MES_ISSUE}，两者不对称是既有实现）——
 *       采购入库、销售出库的流水绝不能露给 MES；</li>
 *   <li>同一 bizId 既有流水又有 POSTED 凭证时带出凭证号；VOID 凭证不算「已记账」；</li>
 *   <li>单批超 100 个单号抛 10001，不能静默截断（截断会让 MES 那边以为「ERP 没收到」）。</li>
 * </ol>
 */
class OpenApiTransactionTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 887001L;
    private static final Long WAREHOUSE = 1L;
    private static final long TX_BASE = 8870001L;
    private static final long VOUCHER_BASE = 8879001L;

    @Autowired
    private OpenApiTransactionService service;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("DELETE FROM inv_transaction WHERE biz_no LIKE 'MR887%'");
        jdbc.update("DELETE FROM fin_voucher WHERE biz_no LIKE 'MR887%'");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("领料单号查到出库流水，并带出 POSTED 凭证号")
    void returnsTransactionWithVoucherNo() {
        tx(TX_BASE, "MR8870001", "MES_OUT", "-10.0000", "120.5000", "MES_WORK_ORDER", 7001L);
        voucher(VOUCHER_BASE, "PZ8870001", "MR8870001", 7001L, "PROD_ISSUE", "POSTED");

        List<OpenApiTransactionView> rows = service.byBizNos(List.of("MR8870001"));

        assertEquals(1, rows.size());
        OpenApiTransactionView v = rows.get(0);
        assertEquals("MR8870001", v.getBizNo());
        assertEquals("MES_OUT", v.getTransType());
        assertEquals(String.valueOf(MATERIAL), v.getMaterialId(), "materialId 必须是字符串，避免前端丢精度");
        assertEquals(0, new BigDecimal("-10").compareTo(v.getQuantity()), "出库流水数量为负，原样返回");
        assertEquals(0, new BigDecimal("120.5").compareTo(v.getCostAmount()));
        assertEquals("PZ8870001", v.getVoucherNo());
    }

    @Test
    @DisplayName("只看 MES 生产流水：采购入库的同名流水不出现")
    void ignoresNonMesBusiness() {
        tx(TX_BASE + 1, "MR8870002", "MES_OUT", "-5.0000", "60.0000", "MES_WORK_ORDER", 7002L);
        tx(TX_BASE + 2, "MR8870002", "PUR_IN", "5.0000", "60.0000", "PURCHASE_RECEIVE", 7003L);

        List<OpenApiTransactionView> rows = service.byBizNos(List.of("MR8870002"));

        assertEquals(1, rows.size(), "采购入库流水不能暴露给 MES");
        assertEquals("MES_OUT", rows.get(0).getTransType());
    }

    @Test
    @DisplayName("领料出库流水的 biz_type 是 MES_ISSUE，必须一并返回（真机口径）")
    void includesMesIssueOutbound() {
        // 真机实证：OpenApiWriteService 出库写 MES_ISSUE，入库写 MES_WORK_ORDER。
        // 只认 MES_WORK_ORDER 会让所有领料单被报成「ERP 查不到流水」。
        tx(TX_BASE + 7, "MR8870007", "MES_OUT", "-3.0000", "18.0000", "MES_ISSUE", 7007L);

        List<OpenApiTransactionView> rows = service.byBizNos(List.of("MR8870007"));

        assertEquals(1, rows.size());
        assertEquals("MES_ISSUE", rows.get(0).getBizType());
        assertEquals("MES_OUT", rows.get(0).getTransType());
    }

    @Test
    @DisplayName("凭证已作废（VOID）不算已记账，voucherNo 留空")
    void voidVoucherIsNotCounted() {
        tx(TX_BASE + 3, "MR8870003", "MES_OUT", "-3.0000", "30.0000", "MES_WORK_ORDER", 7004L);
        voucher(VOUCHER_BASE + 1, "PZ8870003", "MR8870003", 7004L, "PROD_ISSUE", "VOID");

        List<OpenApiTransactionView> rows = service.byBizNos(List.of("MR8870003"));

        assertEquals(1, rows.size());
        assertNull(rows.get(0).getVoucherNo(), "作废凭证在账上已不存在，不能算已记账");
    }

    @Test
    @DisplayName("逻辑删除的凭证不算已记账（自定义查询也不能漏掉 deleted 过滤）")
    void deletedVoucherIsNotCounted() {
        tx(TX_BASE + 4, "MR8870004", "MES_OUT", "-2.0000", "20.0000", "MES_WORK_ORDER", 7005L);
        // 同一 bizId 只可能存在一张有效凭证（uk_fin_voucher_biz 是 deleted=FALSE 的部分索引），
        // 「红冲后重记」的现实做法是作废旧张并让唯一键释放——这里就造那张已删除的
        jdbc.update("INSERT INTO fin_voucher (id, tenant_id, doc_no, voucher_date, biz_type, biz_id, biz_no, "
                        + "total_debit, total_credit, status, version, deleted) "
                        + "VALUES (?, 1, 'PZ8870004', DATE '2026-12-26', 'PROD_ISSUE', 7005, 'MR8870004', "
                        + "0, 0, 'POSTED', 0, TRUE)",
                VOUCHER_BASE + 2);

        List<OpenApiTransactionView> rows = service.byBizNos(List.of("MR8870004"));

        assertEquals(1, rows.size());
        assertNull(rows.get(0).getVoucherNo(), "已逻辑删除的凭证不能算已记账");
    }

    @Test
    @DisplayName("查不到单号返回空数组；空入参也返回空数组（不是全表）")
    void emptyResult() {
        assertTrue(service.byBizNos(List.of("MR8879999")).isEmpty());
        assertTrue(service.byBizNos(List.of()).isEmpty());
        assertTrue(service.byBizNos(null).isEmpty());
    }

    @Test
    @DisplayName("单批超过 100 个单号抛 10001，不能静默截断")
    void rejectsTooManyBizNos() {
        List<String> tooMany = IntStream.rangeClosed(1, 101).mapToObj(i -> "MR8879" + i).toList();

        BusinessException e = assertThrows(BusinessException.class, () -> service.byBizNos(tooMany));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
    }

    @Test
    @DisplayName("一张单号的多条流水（跨批出库）全部返回，顺序按 id")
    void returnsAllLinesOfOneDoc() {
        tx(TX_BASE + 5, "MR8870005", "MES_OUT", "-4.0000", "40.0000", "MES_WORK_ORDER", 7006L);
        tx(TX_BASE + 6, "MR8870005", "MES_OUT", "-6.0000", "66.0000", "MES_WORK_ORDER", 7006L);

        List<OpenApiTransactionView> rows = service.byBizNos(List.of("MR8870005"));

        assertEquals(2, rows.size(), "跨批出库会写多条流水，对账需要看到每一行");
        assertEquals(0, new BigDecimal("-4").compareTo(rows.get(0).getQuantity()));
        assertEquals(0, new BigDecimal("-6").compareTo(rows.get(1).getQuantity()));
    }

    // ---------------------------------------------------------------- 造数

    private void tx(long id, String bizNo, String transType, String qty, String amount,
                    String bizType, long bizId) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, "
                        + "trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, deleted) "
                        + "VALUES (?, 1, ?, ?, 'DEFAULT', ?, ?, ?, ?, ?, ?, 0, FALSE)",
                id, MATERIAL, WAREHOUSE, transType, bizType, bizId, bizNo,
                new BigDecimal(qty), new BigDecimal(amount));
    }

    private void voucher(long id, String docNo, String bizNo, long bizId, String bizType, String status) {
        jdbc.update("INSERT INTO fin_voucher (id, tenant_id, doc_no, voucher_date, biz_type, biz_id, biz_no, "
                        + "total_debit, total_credit, status, version, deleted) "
                        + "VALUES (?, 1, ?, DATE '2026-12-26', ?, ?, ?, 0, 0, ?, 0, FALSE)",
                id, docNo, bizType, bizId, bizNo, status);
    }
}
