package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvStockDaily;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockDailyMapper;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.StockDailyService;
import com.yichen.framework.config.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 库存日结快照：捕获 / 回补幂等 / 前向填充。
 */
@SpringBootTest
@ActiveProfiles("test")
class StockDailySnapshotTest {

    @Autowired private StockDailyService dailyService;
    @Autowired private InvStockMapper stockMapper;
    @Autowired private InvStockDailyMapper dailyMapper;
    @Autowired private InvTransactionMapper transactionMapper;

    private static final Long MATERIAL = 99001L;
    private static final Long WAREHOUSE = 1L;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        dailyMapper.delete(new LambdaQueryWrapper<InvStockDaily>().eq(InvStockDaily::getMaterialId, MATERIAL));
        transactionMapper.delete(new LambdaQueryWrapper<InvTransaction>().eq(InvTransaction::getMaterialId, MATERIAL));
        stockMapper.delete(new LambdaQueryWrapper<InvStock>().eq(InvStock::getMaterialId, MATERIAL));
    }

    private void putStock(String qty, String cost) {
        InvStock s = new InvStock();
        s.setMaterialId(MATERIAL);
        s.setWarehouseId(WAREHOUSE);
        s.setBatchNo("DEFAULT");
        s.setQuantity(new BigDecimal(qty));
        s.setCostPrice(new BigDecimal(cost));
        s.setDeleted(false);
        stockMapper.insert(s);
    }

    private void addTx(String qty, String cost, LocalDateTime time) {
        InvTransaction tx = new InvTransaction();
        tx.setMaterialId(MATERIAL);
        tx.setWarehouseId(WAREHOUSE);
        tx.setBatchNo("DEFAULT");
        tx.setTransType("PUR_IN");
        tx.setQuantity(new BigDecimal(qty));
        tx.setCostAmount(new BigDecimal(cost));
        tx.setTransTime(time);
        tx.setCreatedTime(time);
        tx.setDeleted(false);
        transactionMapper.insert(tx);
    }

    @Test
    void captureRefreshesTodaySnapshot() {
        putStock("10", "5");
        LocalDate today = LocalDate.of(2026, 12, 15);
        dailyService.capture(today, MATERIAL);
        List<InvStockDaily> rows = dailyMapper.selectList(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, MATERIAL));
        assertEquals(1, rows.size());
        assertEquals(0, new BigDecimal("50.0000").compareTo(rows.get(0).getStockValue()));

        // 库存变动后再捕获：同一天覆盖为最新结存
        InvStock s = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, MATERIAL)).get(0);
        s.setQuantity(new BigDecimal("20"));
        stockMapper.updateById(s);
        dailyService.capture(today, MATERIAL);
        rows = dailyMapper.selectList(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, MATERIAL));
        assertEquals(1, rows.size(), "同一天不新增行");
        assertEquals(0, new BigDecimal("100.0000").compareTo(rows.get(0).getStockValue()));
    }

    @Test
    void backfillIsIdempotent() {
        addTx("10", "50", LocalDateTime.of(2026, 12, 13, 10, 0));
        LocalDate from = LocalDate.of(2026, 12, 13);
        LocalDate to = LocalDate.of(2026, 12, 15);
        int first = dailyService.backfill(from, to);
        assertTrue(first > 0, "首次回补应新增快照");
        int second = dailyService.backfill(from, to);
        assertEquals(0, second, "再次回补幂等，不新增");
    }

    @Test
    void valueAtForwardFills() {
        putStock("8", "10");
        LocalDate d1 = LocalDate.of(2026, 12, 10);
        dailyService.capture(d1, MATERIAL);
        List<InvStockDaily> rows = dailyMapper.selectList(new LambdaQueryWrapper<InvStockDaily>()
                .eq(InvStockDaily::getMaterialId, MATERIAL)
                .orderByAsc(InvStockDaily::getStatDate));
        assertEquals(0, new BigDecimal("80.0000").compareTo(StockDailyService.valueAt(rows, d1)));
        assertEquals(0, new BigDecimal("80.0000").compareTo(StockDailyService.valueAt(rows, d1.plusDays(3))),
                "非变动日前向填充取最近快照");
        assertNull(StockDailyService.valueAt(rows, d1.minusDays(1)), "首条快照之前无值");
    }
}
