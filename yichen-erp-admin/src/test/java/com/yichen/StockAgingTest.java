package com.yichen;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.report.dto.AgingBucket;
import com.yichen.report.dto.AgingLayer;
import com.yichen.report.dto.StockAgingResponse;
import com.yichen.report.dto.StockAgingRow;
import com.yichen.report.service.StockAgingService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 存货库龄与呆滞分析（M72，{@code docs/stock-aging-design.md}）。
 *
 * <p>锁的是五件事：<b>FIFO 回放</b>（例 1~4）、<b>层合计恒等于台账</b>（例 6/7/15）、
 * <b>只有非限制桶进库龄</b>（例 8/10/20/22）、<b>动销白名单不含调拨与状态转移</b>（例 11~13）、
 * <b>汇总不按当前页</b>（例 16）。</p>
 *
 * <p>造数直接写 {@code inv_stock} + {@code inv_transaction}：报表读的就是这两张表，
 * 「流水怎么来的」在 M6/M40/M42 已锁过，这里再造订单只会让用例变慢。</p>
 */
class StockAgingTest extends PostgresIntegrationTest {

    private static final Long WH_A = 884201L;
    private static final Long WH_B = 884202L;
    private static final Long MAT = 884203L;

    @Autowired private StockAgingService agingService;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InvStockMapper stockMapper;
    @Autowired private InvTransactionMapper txMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("report:analysis"))));
        BaseMaterial m = new BaseMaterial();
        m.setId(MAT);
        m.setCode("AG-MAT");
        m.setName("库龄测试物料");
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setTracking("NONE");
        m.setDeleted(false);
        materialMapper.insert(m);
        insertWarehouse(WH_A, "AG-WH-A", "库龄测试A仓");
        insertWarehouse(WH_B, "AG-WH-B", "库龄测试B仓");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ FIFO 回放（例 1~4）

    @Test
    @DisplayName("1 单层：一笔入库 100、无出库 → 1 层，最老 = 最新 = 该笔天数，recon 为 0")
    void singleLayer() {
        stock(WH_A, "B1", "100", "10");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(1, row.getLayerCount());
        assertEquals(10L, row.getOldestAgeDays());
        assertEquals(10L, row.getNewestAgeDays());
        assertEquals(0, new BigDecimal("100").compareTo(row.getStockQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getReconQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getOverIssuedQty()));
        assertFalse(row.isHasNoDateLayer());
    }

    @Test
    @DisplayName("2 FIFO 先吃最老层：入 100（10 天前）+ 入 50（2 天前），出 120 → 剩 30 全在 2 天前那层")
    void fifoConsumesOldest() {
        stock(WH_A, "B1", "30", "10");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(2), "50", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(1), "-120", "SALE_OUT");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(1, row.getLayerCount(), "首层被吃光，只剩第二层");
        assertEquals(2L, row.getOldestAgeDays(), "最老库龄应是第二层的 2 天，而不是入库时的 10 天");
        assertEquals(0, new BigDecimal("30").compareTo(row.getAgeDetail().get(0).getQty()));
    }

    @Test
    @DisplayName("3 恰好耗尽首层：出 100 → 只剩第二层，层数 1")
    void fifoExactConsume() {
        stock(WH_A, "B1", "50", "10");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(2), "50", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(1), "-100", "SALE_OUT");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(1, row.getLayerCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getOverIssuedQty()), "恰好耗尽不应记出超");
        assertEquals(2L, row.getOldestAgeDays());
    }

    @Test
    @DisplayName("4 出超：入 100 → 出 150（队列空记 50）→ 再入 100，台账 50、层 50，不抛异常")
    void fifoOverIssue() {
        stock(WH_A, "B1", "50", "10");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(5), "-150", "SALE_OUT");
        tx(WH_A, "B1", daysAgo(1), "100", "RECEIVE_IN");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(0, new BigDecimal("50").compareTo(row.getOverIssuedQty()), "队列空后还差 50，单独记出超");
        // 出超的 50 不补负层（负层会让「层合计 = 台账」变成负数），
        // 而是靠「回放 100 ＞ 台账 50，裁最早层 50」把层合计拉回台账
        assertEquals(0, new BigDecimal("50").compareTo(row.getStockQty()));
        assertEquals(0, new BigDecimal("50").compareTo(layerQtySum(row)));
        assertEquals(-1, row.getReconQty().signum(), "流水多于台账，差额为负");
    }

    // ------------------------------------------------------------ 档位与差额（例 5~7）

    @Test
    @DisplayName("5 四层落四档：10/45/100/200 天分别落 0-30 / 31-60 / 91-180 / 180+")
    void bucketsDistribute() {
        stock(WH_A, "B1", "355", "2");
        tx(WH_A, "B1", daysAgo(200), "200", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(100), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(45), "45", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(10), "10", "RECEIVE_IN");

        StockAgingResponse resp = query(null, null, null, null, null);
        StockAgingRow row = onlyRow(resp);
        assertEquals("180+", row.getOldestBucket());
        assertEquals(200L, row.getOldestAgeDays());
        assertEquals(10L, row.getNewestAgeDays());
        // 加权库龄 = (200*200 + 100*100 + 45*45 + 10*10) / 355 = 52125 / 355 ≈ 146.83 → 147
        assertEquals(147L, row.getWeightedAgeDays());

        assertEquals(0, new BigDecimal("10").compareTo(bucket(resp, "0-30").getQty()));
        assertEquals(0, new BigDecimal("45").compareTo(bucket(resp, "31-60").getQty()));
        assertEquals(0, new BigDecimal("100").compareTo(bucket(resp, "91-180").getQty()));
        assertEquals(0, new BigDecimal("200").compareTo(bucket(resp, "180+").getQty()));
        assertEquals(0, new BigDecimal("400").compareTo(bucket(resp, "180+").getAmount()), "200 × 2");
        assertEquals(0, new BigDecimal("710").compareTo(resp.getFilteredAmount()), "355 × 2");
        assertEquals(0, new BigDecimal("355").compareTo(bucketQtyTotal(resp)), "六档数量之和 = 台账数量");
    }

    @Test
    @DisplayName("6 台账多于流水：补「无入库日期」层，reconQty 为正，层合计仍等于台账")
    void reconPositiveFillsNoDate() {
        stock(WH_A, "B1", "200", "3");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(0, new BigDecimal("100").compareTo(row.getReconQty()));
        assertTrue(row.isHasNoDateLayer());
        assertEquals(2, row.getLayerCount());
        assertEquals(0, new BigDecimal("200").compareTo(layerQtySum(row)));
        AgingLayer noDate = row.getAgeDetail().get(row.getAgeDetail().size() - 1);
        assertNull(noDate.getInTime());
        assertEquals("NO_DATE", noDate.getBucket());
    }

    @Test
    @DisplayName("7 流水多于台账：从最早层裁掉，reconQty 为负，层合计仍等于台账")
    void reconNegativeTrimsOldest() {
        stock(WH_A, "B1", "100", "3");
        tx(WH_A, "B1", daysAgo(20), "120", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(10), "80", "RECEIVE_IN");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(-1, row.getReconQty().signum());
        assertEquals(0, new BigDecimal("100").compareTo(layerQtySum(row)));
        assertEquals(2, row.getLayerCount(), "裁掉 100 后最早层还剩 20，层没被整段吃掉");
        assertEquals(0, new BigDecimal("20").compareTo(row.getAgeDetail().get(0).getQty()));
        assertEquals(20L, row.getOldestAgeDays());
    }

    // ------------------------------------------------------------ 桶与状态转移（例 8、10）

    @Test
    @DisplayName("8 质检量不进库龄：qc_qty 只做只读展示，不进层、不进金额")
    void qcBucketExcluded() {
        stock(WH_A, "B1", "100", "5", "40");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");

        StockAgingResponse resp = query(null, null, null, null, null);
        StockAgingRow row = onlyRow(resp);
        assertEquals(0, new BigDecimal("40").compareTo(row.getQcQty()));
        assertEquals(0, new BigDecimal("100").compareTo(layerQtySum(row)), "层只含非限制的 100");
        assertEquals(0, new BigDecimal("500").compareTo(row.getAmount()), "金额只算 100 × 5");
        assertEquals(0, new BigDecimal("40").compareTo(resp.getQcQty()), "汇总里 qcQty 单独可见");
        assertEquals(0, new BigDecimal("500").compareTo(resp.getLedgerTotalAmount()));
    }

    @Test
    @DisplayName("10 状态转移的 UNRESTRICTED 减量按 FIFO 消耗，QC 那条不参与")
    void statusTransferOutConsumesFifo() {
        stock(WH_A, "B1", "138", "1", "12");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(2), "50", "RECEIVE_IN");
        txStatus(WH_A, "B1", daysAgo(1), "-12", "UN_TO_QC", "UNRESTRICTED");
        txStatus(WH_A, "B1", daysAgo(1), "12", "UN_TO_QC", "QC");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(0, new BigDecimal("138").compareTo(layerQtySum(row)));
        assertEquals(2, row.getLayerCount());
        assertEquals(10L, row.getOldestAgeDays());
        assertEquals(0, new BigDecimal("88").compareTo(row.getAgeDetail().get(0).getQty()), "最老层从 100 被扣到 88");
    }

    @Test
    @DisplayName("9 调拨成对进出：A 仓减 4、B 仓加 4，两仓合计金额不变")
    void transferPairNeutral() {
        stock(WH_A, "B1", "6", "2");
        tx(WH_A, "B1", daysAgo(10), "10", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(1), "-4", "TRANSFER_OUT");
        stock(WH_B, "B1", "4", "2");
        tx(WH_B, "B1", daysAgo(1), "4", "TRANSFER_IN");

        StockAgingResponse resp = query(null, null, null, null, null);
        assertEquals(2, resp.getTotal());
        assertEquals(0, new BigDecimal("10").compareTo(resp.getLedgerTotalQty()));
        assertEquals(0, new BigDecimal("20").compareTo(resp.getLedgerTotalAmount()), "转出转入不改两仓合计");
        for (StockAgingRow row : resp.getRows()) {
            assertEquals(0, BigDecimal.ZERO.compareTo(row.getReconQty()), "成对流水不该留下回放差额");
            if (WH_A.equals(row.getWarehouseId())) {
                assertEquals(0, new BigDecimal("6").compareTo(layerQtySum(row)), "A 仓最老层被扣到 6");
            } else {
                assertEquals(1L, row.getOldestAgeDays(), "B 仓那层是昨天转进来的");
            }
        }
    }

    // ------------------------------------------------------------ 呆滞判定（例 11~13）

    @Test
    @DisplayName("11 停用天数按最后动销日：100 天前卖过 → idleDays = 100（不是 200）、SLOW")
    void idleDaysFromLastOut() {
        stock(WH_A, "B1", "90", "1");
        tx(WH_A, "B1", daysAgo(200), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(100), "-10", "SALE_OUT");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(100L, row.getIdleDays());
        assertEquals("SLOW", row.getIdleTag());
        assertEquals(200L, row.getOldestAgeDays(), "库龄仍是 200：动销只影响「停用天数」，不改层龄");
    }

    @Test
    @DisplayName("12 超 180 天无消耗判 DEAD，slow/dead 汇总金额正确")
    void deadOver180() {
        stock(WH_A, "B1", "100", "2");
        tx(WH_A, "B1", daysAgo(200), "100", "RECEIVE_IN");

        StockAgingResponse resp = query(null, null, null, null, null);
        StockAgingRow row = onlyRow(resp);
        assertEquals("DEAD", row.getIdleTag());
        assertEquals(0, new BigDecimal("100").compareTo(resp.getDeadQty()));
        assertEquals(0, new BigDecimal("200").compareTo(resp.getDeadAmount()));
        assertEquals(1, resp.getDeadRowCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getSlowQty()));
    }

    @Test
    @DisplayName("13 调拨不算动销：只有 200 天前的 TRANSFER_OUT，仍判 DEAD")
    void transferIsNotConsumption() {
        stock(WH_A, "B1", "90", "1");
        tx(WH_A, "B1", daysAgo(200), "100", "RECEIVE_IN");
        tx(WH_A, "B1", daysAgo(200), "-10", "TRANSFER_OUT");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(200L, row.getIdleDays());
        assertEquals("DEAD", row.getIdleTag());
    }

    // ------------------------------------------------------------ 两套合计与筛选（例 14~16、18）

    @Test
    @DisplayName("14 台账合计 = Σ(数量 × 单价)，两行不同单价也成立")
    void ledgerTotalMatchesLedger() {
        stock(WH_A, "B1", "100", "2");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");
        stock(WH_A, "B2", "50", "4");
        tx(WH_A, "B2", daysAgo(5), "50", "RECEIVE_IN");

        StockAgingResponse resp = query(null, null, null, null, null);
        assertEquals(0, new BigDecimal("150").compareTo(resp.getLedgerTotalQty()), "100 + 50");
        assertEquals(0, new BigDecimal("400").compareTo(resp.getLedgerTotalAmount()), "100×2 + 50×4");
        assertEquals(0, new BigDecimal("400").compareTo(resp.getFilteredAmount()));
    }

    @Test
    @DisplayName("15 筛分档只改页面口径：filteredAmount 缩小，ledgerTotalAmount 不变")
    void filterDoesNotChangeLedgerTotal() {
        stock(WH_A, "OLD", "10", "10");
        tx(WH_A, "OLD", daysAgo(200), "10", "RECEIVE_IN");
        stock(WH_A, "NEW", "5", "10");
        tx(WH_A, "NEW", daysAgo(3), "5", "RECEIVE_IN");

        StockAgingResponse all = query(null, null, null, null, null);
        assertEquals(0, new BigDecimal("150").compareTo(all.getLedgerTotalAmount()));

        StockAgingResponse filtered = query(null, "180+", null, null, null);
        assertEquals(1, filtered.getTotal());
        assertEquals(0, new BigDecimal("100").compareTo(filtered.getFilteredAmount()));
        assertEquals(0, new BigDecimal("150").compareTo(filtered.getLedgerTotalAmount()),
                "分档属「视图」，不能改变台账合计");
    }

    @Test
    @DisplayName("16 六档汇总在分页之前算：pageSize=20、25 行时档位数量之和仍等于 filteredQty")
    void bucketSummaryOverAllRows() {
        for (int i = 0; i < 25; i++) {
            stock(WH_A, "B" + i, "10", "1");
            // 每 5 行换一个档位：0-30 / 31-60 / 61-90 / 91-180 / 180+
            tx(WH_A, "B" + i, daysAgo(switch (i % 5) {
                case 0 -> 5;
                case 1 -> 40;
                case 2 -> 70;
                case 3 -> 120;
                default -> 200;
            }), "10", "RECEIVE_IN");
        }

        StockAgingResponse resp = query(null, null, null, null, 20);
        assertEquals(25, resp.getTotal());
        assertEquals(20, resp.getRows().size(), "明细按页返回");
        assertEquals(0, new BigDecimal("250").compareTo(resp.getFilteredQty()));

        BigDecimal bucketQty = BigDecimal.ZERO;
        long rowSum = 0;
        for (AgingBucket b : resp.getBuckets()) {
            bucketQty = bucketQty.add(b.getQty());
            rowSum += b.getRowCount();
            assertTrue(b.getRowCount() <= 25, "单档行数不可能超过总行数");
        }
        assertEquals(0, bucketQty.compareTo(resp.getFilteredQty()), "六档数量之和必须等于 filteredQty");
        assertTrue(rowSum >= 25, "行数之和 ≥ 明细行数（跨档行会在多档各计一次）");
        // 25 行里 5 档各 5 行，本用例没有跨档行，所以行数之和正好 25
        assertEquals(25, rowSum);
    }

    @Test
    @DisplayName("18 仓库筛选属「范围」：只回该仓的行，台账合计变成该仓的合计")
    void warehouseFilter() {
        stock(WH_A, "B1", "100", "2");
        tx(WH_A, "B1", daysAgo(10), "100", "RECEIVE_IN");
        stock(WH_B, "B1", "50", "2");
        tx(WH_B, "B1", daysAgo(10), "50", "RECEIVE_IN");

        StockAgingResponse resp = agingService.aging(WH_B, null, null, null, null, 1, 20, null);
        assertEquals(1, resp.getTotal());
        assertEquals(0, new BigDecimal("100").compareTo(resp.getLedgerTotalAmount()), "只算 B 仓 50 × 2");
        assertEquals(WH_B, resp.getRows().get(0).getWarehouseId());
    }

    // ------------------------------------------------------------ 边界（例 17、19~22）

    @Test
    @DisplayName("17 asOf 只能是今天：昨天、明天都报 10001；不传则回今天")
    void asOfMustBeToday() {
        stock(WH_A, "B1", "10", "1");
        tx(WH_A, "B1", daysAgo(5), "10", "RECEIVE_IN");

        BusinessException yesterday = assertThrows(BusinessException.class,
                () -> agingService.aging(null, null, null, null, null, 1, 20, LocalDate.now().minusDays(1)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), yesterday.getCode());
        assertThrows(BusinessException.class,
                () -> agingService.aging(null, null, null, null, null, 1, 20, LocalDate.now().plusDays(1)));
        assertEquals(LocalDate.now(), query(null, null, null, null, null).getAsOf());
    }

    @Test
    @DisplayName("19 空库：0 行、所有合计为 0，六档仍然齐全，不抛")
    void emptyStock() {
        StockAgingResponse resp = query(null, null, null, null, null);
        assertEquals(0, resp.getTotal());
        assertTrue(resp.getRows().isEmpty());
        assertEquals(6, resp.getBuckets().size(), "六档必须齐，前端卡片直接按档位渲染");
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getLedgerTotalAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getFilteredQty()));
        assertFalse(resp.isTxLimitExceeded());
    }

    @Test
    @DisplayName("20 纯质检行（quantity=0 但 qc_qty>0）不进明细")
    void zeroQtyRowIgnored() {
        stock(WH_A, "QC1", "0", "5", "40");
        stock(WH_A, "OK1", "10", "5");
        tx(WH_A, "OK1", daysAgo(5), "10", "RECEIVE_IN");

        StockAgingResponse resp = query(null, null, null, null, null);
        assertEquals(1, resp.getTotal());
        assertEquals("OK1", resp.getRows().get(0).getBatchNo());
        assertEquals(0, BigDecimal.ZERO.compareTo(resp.getQcQty()),
                "纯质检行不出现在明细，它的 qc 量也就不进汇总（明细里没有它）");
    }

    @Test
    @DisplayName("21 单价为 0：金额 0、档位照常，不报错")
    void zeroCostPrice() {
        stock(WH_A, "B1", "10", "0");
        tx(WH_A, "B1", daysAgo(5), "10", "RECEIVE_IN");

        StockAgingRow row = onlyRow(query(null, null, null, null, null));
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getAmount()));
        assertEquals("0-30", row.getOldestBucket());
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getReconQty()));
    }

    @Test
    @DisplayName("22 台账有量但流水全在非限制之外：整行 NO_DATE、UNKNOWN、idleDays 为 null")
    void noDateOnlyIsUnknown() {
        stock(WH_A, "B1", "100", "2");
        txStatus(WH_A, "B1", daysAgo(30), "100", "QC_IN", "QC");

        StockAgingResponse resp = query(null, null, null, null, null);
        StockAgingRow row = onlyRow(resp);
        assertTrue(row.isHasNoDateLayer());
        assertNull(row.getOldestAgeDays());
        assertNull(row.getWeightedAgeDays());
        assertNull(row.getIdleDays());
        assertEquals("UNKNOWN", row.getIdleTag());
        assertEquals("NO_DATE", row.getOldestBucket());
        assertEquals(0, new BigDecimal("100").compareTo(bucket(resp, "NO_DATE").getQty()));
        assertEquals(0, new BigDecimal("200").compareTo(resp.getUnknownAmount()));
        assertEquals(1, resp.getUnknownRowCount());
    }

    // ------------------------------------------------------------ 辅助

    private StockAgingResponse query(String keyword, String bucket, String idleTag, String sort, Integer pageSize) {
        return agingService.aging(null, keyword, bucket, idleTag, sort, 1, pageSize, null);
    }

    /** 用例里只用一行数据时用它，顺便断言「确实只有一行」 */
    private StockAgingRow onlyRow(StockAgingResponse resp) {
        assertEquals(1, resp.getTotal(), "本用例预期只有一行库龄");
        return resp.getRows().get(0);
    }

    private static AgingBucket bucket(StockAgingResponse resp, String name) {
        return resp.getBuckets().stream().filter(b -> name.equals(b.getBucket())).findFirst().orElseThrow();
    }

    private static BigDecimal bucketQtyTotal(StockAgingResponse resp) {
        BigDecimal sum = BigDecimal.ZERO;
        for (AgingBucket b : resp.getBuckets()) {
            sum = sum.add(b.getQty());
        }
        return sum;
    }

    private static BigDecimal layerQtySum(StockAgingRow row) {
        BigDecimal sum = BigDecimal.ZERO;
        for (AgingLayer l : row.getAgeDetail()) {
            sum = sum.add(l.getQty());
        }
        return sum;
    }

    private static LocalDateTime daysAgo(int days) {
        return LocalDateTime.now().minusDays(days);
    }

    private void insertWarehouse(Long id, String code, String name) {
        BaseWarehouse w = new BaseWarehouse();
        w.setId(id);
        w.setCode(code);
        w.setName(name);
        w.setStatus("ENABLED");
        w.setDeleted(false);
        warehouseMapper.insert(w);
    }

    private void stock(Long warehouseId, String batchNo, String qty, String price) {
        stock(warehouseId, batchNo, qty, price, "0");
    }

    private void stock(Long warehouseId, String batchNo, String qty, String price, String qcQty) {
        InvStock s = new InvStock();
        s.setId(IdWorker.getId());
        s.setMaterialId(MAT);
        s.setWarehouseId(warehouseId);
        s.setBatchNo(batchNo);
        s.setQuantity(new BigDecimal(qty));
        s.setQcQty(new BigDecimal(qcQty));
        s.setBlockedQty(BigDecimal.ZERO);
        s.setLockedQty(BigDecimal.ZERO);
        s.setCostPrice(new BigDecimal(price));
        s.setDeleted(false);
        stockMapper.insert(s);
    }

    private void tx(Long warehouseId, String batchNo, LocalDateTime time, String qty, String transType) {
        txStatus(warehouseId, batchNo, time, qty, transType, "UNRESTRICTED");
    }

    private void txStatus(Long warehouseId, String batchNo, LocalDateTime time, String qty,
                          String transType, String stockStatus) {
        InvTransaction t = new InvTransaction();
        t.setId(IdWorker.getId());
        t.setMaterialId(MAT);
        t.setWarehouseId(warehouseId);
        t.setBatchNo(batchNo);
        t.setTransType(transType);
        t.setBizType("TEST");
        t.setBizNo("AG-" + transType);
        t.setQuantity(new BigDecimal(qty));
        t.setCostAmount(BigDecimal.ZERO);
        t.setStockStatus(stockStatus);
        t.setTransTime(time);
        t.setDeleted(false);
        txMapper.insert(t);
    }
}
