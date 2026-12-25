package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.AgingSalesmanRow;
import com.yichen.finance.dto.AgingSalesmanSummary;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.service.AgingService;
import com.yichen.finance.service.ArapService;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.service.InventoryService;
import com.yichen.report.controller.AnalysisController;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.entity.SalesOrderItem;
import com.yichen.sales.mapper.SalesOrderItemMapper;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M84 应收按业务员（设计见 docs/ar-salesman-aging-design.md）。
 *
 * <p>锁死三条最容易被改坏的口径：
 * <ol>
 *   <li><b>快照定格</b>：应收的业务员在生成那一刻写死，客户之后改归属不回溯历史（D4）；</li>
 *   <li><b>两套分组同源</b>：按单位与按业务员的未结合计必须逐分相等，否则取数口分叉了；</li>
 *   <li><b>未分派不是人</b>：{@code null} 行排最后、不参与「业务员数」、不编假 id。</li>
 * </ol>
 */
class SalesmanAgingTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(8840000L);
    private static final AtomicLong DOC_SEQ = new AtomicLong(8840L);

    /** 两个业务员：固定 id + 幂等插入（sys_user 在 KEEP_TABLES 里，跨类不清，见坑 28） */
    private static final Long SM_ZHANG = 992001L;
    private static final Long SM_LI = 992002L;

    private static final Long CUS_A = 991001L;
    private static final Long CUS_B = 991002L;
    private static final Long MATERIAL = 991011L;
    private static final Long WAREHOUSE = 991012L;

    @Autowired private AgingService agingService;
    @Autowired private ArapService arapService;
    @Autowired private AnalysisController analysisController;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InventoryService inventoryService;
    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService deliveryService;
    @Autowired private SalesOrderItemMapper orderItemMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        seedUsers();
        seedMasterData();
        cleanFixtures();
    }

    // ------------------------------------------------------------ T1 / T2 快照来源

    @Test
    @DisplayName("T1 客户有归属、订单未指定 → 应收取客户归属")
    void snapshotFallsBackToCustomer() {
        BaseCustomer cus = customer(CUS_A, "SALESMAN-CUS-A", "快照客户A");
        setCustomerSalesman(cus.getId(), SM_ZHANG);

        SalesOrder order = approvedOrder(cus.getId(), null);
        SalesDelivery delivery = newDelivery(order, "2");
        deliveryService.approve(delivery.getId());

        assertEquals(SM_ZHANG, salesmanOfDelivery(delivery), "订单没指定签单人，应取客户归属");
    }

    @Test
    @DisplayName("T2 客户归张三、订单指定李四 → 应收取订单签单人（订单优先于客户）")
    void snapshotPrefersOrderSalesman() {
        BaseCustomer cus = customer(CUS_A, "SALESMAN-CUS-A", "快照客户A");
        setCustomerSalesman(cus.getId(), SM_ZHANG);

        SalesOrder order = approvedOrder(cus.getId(), SM_LI);
        SalesDelivery delivery = newDelivery(order, "2");
        deliveryService.approve(delivery.getId());

        assertEquals(SM_LI, salesmanOfDelivery(delivery), "订单上明确指定了签单人，客户归属不能覆盖它");
    }

    // ------------------------------------------------------------ T3 交叉护栏

    @Test
    @DisplayName("T3 交叉护栏：同 asOf/basis，按单位 Σ未结 = 按业务员 Σ未结（逐分相等）")
    void twoGroupingsAgreeOnTotal() {
        receivable(CUS_A, "1000", SM_ZHANG, TODAY.minusDays(10), TODAY.plusDays(20));
        receivable(CUS_A, "500", SM_LI, TODAY.minusDays(40), TODAY.minusDays(5));
        receivable(CUS_B, "300", null, TODAY.minusDays(70), TODAY.minusDays(30));

        for (String basis : List.of("BIZ_DATE", "DUE_DATE")) {
            AgingSummary byPartner = agingService.summary("RECEIVABLE", TODAY, basis, null, null, null, null);
            AgingSalesmanSummary bySalesman = agingService.bySalesman(TODAY, basis, null, null, null);
            assertEquals(0, byPartner.getTotal().getOutstanding().compareTo(bySalesman.getTotal().getOutstanding()),
                    "两套分组必须给出同一个未结合计（basis=" + basis + "）");
            assertEquals(0, byPartner.getTotal().getOverdueAmount().compareTo(bySalesman.getTotal().getOverdueAmount()),
                    "逾期金额也必须一致（basis=" + basis + "）");
        }
    }

    // ------------------------------------------------------------ T4 三行排序

    @Test
    @DisplayName("T4 两个业务员 + 一笔未分派 → 3 行，未分派排最后，合计是三行之和")
    void rowsSortedWithUnassignedLast() {
        receivable(CUS_A, "100", SM_ZHANG, TODAY.minusDays(5), TODAY.plusDays(25));
        receivable(CUS_A, "900", SM_LI, TODAY.minusDays(5), TODAY.plusDays(25));
        receivable(CUS_B, "50", null, TODAY.minusDays(5), TODAY.plusDays(25));

        AgingSalesmanSummary s = agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null);

        assertEquals(3, s.getRows().size());
        assertEquals(SM_LI, s.getRows().get(0).getSalesmanId(), "未结金额大的在前");
        assertEquals(SM_ZHANG, s.getRows().get(1).getSalesmanId());
        assertNull(s.getRows().get(2).getSalesmanId(), "未分派永远排最后");
        assertEquals("未分派（历史单）", s.getRows().get(2).getSalesmanName());

        assertMoney("1050", s.getTotal().getOutstanding());
        assertEquals(2, s.getTotal().getSalesmanCount(), "「业务员数」不含未分派");
        assertFalse(s.isTruncated());
    }

    // ------------------------------------------------------------ T5 归属不回溯

    @Test
    @DisplayName("T5 客户改归属后查历史账龄 → 历史应收仍归原业务员（D4 核心）")
    void changingCustomerOwnerDoesNotRewriteHistory() {
        BaseCustomer cus = customer(CUS_A, "SALESMAN-CUS-A", "快照客户A");
        setCustomerSalesman(cus.getId(), SM_ZHANG);
        receivable(cus.getId(), "1000", SM_ZHANG, TODAY.minusDays(10), TODAY.plusDays(20));

        // 客户转给李四
        setCustomerSalesman(cus.getId(), SM_LI);

        AgingSalesmanSummary s = agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null);
        AgingSalesmanRow zhang = rowOf(s, SM_ZHANG);
        assertMoney("1000", zhang.getOutstanding());
        assertTrue(s.getRows().stream().noneMatch(r -> SM_LI.equals(r.getSalesmanId())),
                "张三历史上卖出去的钱，客户转手后仍然算张三的");
    }

    // ------------------------------------------------------------ T6 / T7 改签单人

    @Test
    @DisplayName("T6 订单已出库后改签单人 → 30002，原签单人不变")
    void cannotChangeSalesmanAfterDelivery() {
        BaseCustomer cus = customer(CUS_A, "SALESMAN-CUS-A", "快照客户A");
        SalesOrder order = approvedOrder(cus.getId(), SM_ZHANG);
        SalesDelivery delivery = newDelivery(order, "1");
        deliveryService.approve(delivery.getId());

        SalesOrderRequest req = orderRequest(cus.getId(), SM_LI);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> salesOrderService.update(order.getId(), req));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode(),
                "已出库的订单改签单人必须被拦住（应收已按原签单人定格）");
        assertEquals(SM_ZHANG, salesOrderService.detail(order.getId()).getOrder().getSalesmanId());
    }

    @Test
    @DisplayName("T7 未出库的草稿订单改签单人 → 成功，后续出库生成的应收用新签单人")
    void canChangeSalesmanWithoutDelivery() {
        BaseCustomer cus = customer(CUS_A, "SALESMAN-CUS-A", "快照客户A");
        // 走现有改单规则（只有 DRAFT/REJECTED 能改，D9），所以这里拿草稿单测
        SalesOrder order = salesOrderService.create(orderRequest(cus.getId(), SM_ZHANG));

        salesOrderService.update(order.getId(), orderRequest(cus.getId(), SM_LI));
        assertEquals(SM_LI, salesOrderService.detail(order.getId()).getOrder().getSalesmanId());

        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());
        SalesDelivery delivery = newDelivery(salesOrderService.detail(order.getId()).getOrder(), "1");
        deliveryService.approve(delivery.getId());

        assertEquals(SM_LI, salesmanOfDelivery(delivery), "出库生成的应收必须用改后的签单人");
    }

    // ------------------------------------------------------------ T8 / T9 / T10 补录

    @Test
    @DisplayName("T8 补录未分派应收 → 成功，账龄里出现该业务员行、未分派金额减少")
    void assignUnassignedReceivable() {
        FinReceivable ar = receivable(CUS_A, "700", null, TODAY.minusDays(3), TODAY.plusDays(27));
        assertMoney("700", rowOf(agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null), null).getOutstanding());

        arapService.assignSalesman(ar.getId(), SM_ZHANG);

        AgingSalesmanSummary s = agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null);
        assertMoney("700", rowOf(s, SM_ZHANG).getOutstanding());
        assertTrue(s.getRows().stream().noneMatch(r -> r.getSalesmanId() == null),
                "补录之后不该再有未分派行");
    }

    @Test
    @DisplayName("T9 补录已归属应收 → 30002（只允许 null → 某人，不允许 A → B）")
    void cannotReassignOwnedReceivable() {
        FinReceivable ar = receivable(CUS_A, "300", SM_ZHANG, TODAY.minusDays(3), TODAY.plusDays(27));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.assignSalesman(ar.getId(), SM_LI));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertEquals(SM_ZHANG, receivableMapper.selectById(ar.getId()).getSalesmanId(), "原归属不能被覆盖");
    }

    @Test
    @DisplayName("T10 补录时指定不存在的用户 → 10001")
    void assignToUnknownUserFails() {
        FinReceivable ar = receivable(CUS_A, "300", null, TODAY.minusDays(3), TODAY.plusDays(27));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> arapService.assignSalesman(ar.getId(), 999999999L));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertNull(receivableMapper.selectById(ar.getId()).getSalesmanId());
    }

    // ------------------------------------------------------------ T11 应付不支持

    @Test
    @DisplayName("T11 按业务员传 type=PAYABLE → 10001（静默返回应收数据是最糟的结果）")
    void payableNotSupported() {
        // 控制器上有 @PreAuthorize('report:analysis')，直接调要走一遍安全上下文
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                1L, null, List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("report:analysis")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> analysisController.agingBySalesman("PAYABLE", TODAY, "BIZ_DATE", null, null, null));
            assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
            // 显式传 RECEIVABLE 正常
            assertNotNull(analysisController.agingBySalesman("RECEIVABLE", TODAY, "BIZ_DATE", null, null, null).getData());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    // ------------------------------------------------------------ T12 基准口径

    @Test
    @DisplayName("T12 同一笔单 BIZ_DATE 与 DUE_DATE 落不同档，各自按自己的边界算")
    void basisSwitchesBucket() {
        // 业务日 40 天前（31-60 档），到期日在 10 天后（0-30 档）
        receivable(CUS_A, "100", SM_ZHANG, TODAY.minusDays(40), TODAY.plusDays(10));

        AgingSalesmanRow byBiz = rowOf(agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null), SM_ZHANG);
        assertMoney("100", byBiz.getBucket31To60());
        assertMoney("0", byBiz.getOverdueAmount());

        AgingSalesmanRow byDue = rowOf(agingService.bySalesman(TODAY, "DUE_DATE", null, null, null), SM_ZHANG);
        assertMoney("100", byDue.getBucket0To30());
        assertMoney("0", byDue.getBucket31To60());
        assertMoney("100", byDue.getOutstanding());
    }

    // ------------------------------------------------------------ T13 过滤

    @Test
    @DisplayName("T13 onlyOverdue / minOutstanding 过滤：被滤掉的行不进合计")
    void filtersExcludeFromTotal() {
        receivable(CUS_A, "1000", SM_ZHANG, TODAY.minusDays(60), TODAY.minusDays(30)); // 逾期
        receivable(CUS_A, "2000", SM_LI, TODAY.minusDays(5), TODAY.plusDays(25));      // 未逾期
        receivable(CUS_A, "50", null, TODAY.minusDays(5), TODAY.plusDays(25));         // 小额

        AgingSalesmanSummary onlyOverdue = agingService.bySalesman(TODAY, "BIZ_DATE", null, null, true);
        assertEquals(1, onlyOverdue.getRows().size());
        assertMoney("1000", onlyOverdue.getTotal().getOutstanding());

        AgingSalesmanSummary big = agingService.bySalesman(TODAY, "BIZ_DATE", null, new BigDecimal("100"), null);
        assertEquals(2, big.getRows().size(), "未分派的 50 被金额下限滤掉");
        assertMoney("3000", big.getTotal().getOutstanding());
        assertEquals(2, big.getTotal().getSalesmanCount(), "被滤掉的未分派行不增加业务员数");
    }

    // ------------------------------------------------------------ T14 / T15 人员状态

    @Test
    @DisplayName("T14 业务员已停用 → 行仍显示姓名 + status=DISABLED，金额照算")
    void disabledSalesmanStillCounted() {
        setUserStatus(SM_LI, "DISABLED");
        try {
            receivable(CUS_A, "800", SM_LI, TODAY.minusDays(5), TODAY.plusDays(25));
            AgingSalesmanRow row = rowOf(agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null), SM_LI);
            assertEquals("李娜", row.getSalesmanName());
            assertEquals("DISABLED", row.getSalesmanStatus());
            assertMoney("800", row.getOutstanding());
        } finally {
            setUserStatus(SM_LI, "ENABLED");
        }
    }

    @Test
    @DisplayName("T15 业务员被逻辑删除 → 姓名回退 业务员#id，不 500、金额照算")
    void deletedSalesmanFallsBackToId() {
        Long ghost = 992009L;
        insertUser(ghost, "sm_ghost", "幽灵业务员");
        receivable(CUS_A, "420", ghost, TODAY.minusDays(5), TODAY.plusDays(25));
        jdbc.update("UPDATE sys_user SET deleted = TRUE WHERE id = ?", ghost);
        try {
            AgingSalesmanRow row = rowOf(agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null), ghost);
            assertEquals("业务员#" + ghost, row.getSalesmanName());
            assertNull(row.getSalesmanStatus(), "档案查不到就没有状态，不编 EMPLOYED 之类的假值");
            assertMoney("420", row.getOutstanding());
        } finally {
            jdbc.update("UPDATE sys_user SET deleted = FALSE WHERE id = ?", ghost);
        }
    }

    // ------------------------------------------------------------ T16 截断

    @Test
    @DisplayName("T16 201 个业务员 → 返回 200 行 + truncated，合计仍是全量")
    void truncatesButTotalStaysFull() {
        BigDecimal expected = BigDecimal.ZERO;
        for (int i = 0; i < 201; i++) {
            Long uid = 993000L + i;
            insertUser(uid, "sm_bulk_" + i, "批量业务员" + i);
            receivable(CUS_A, "10", uid, TODAY.minusDays(5), TODAY.plusDays(25));
            expected = expected.add(new BigDecimal("10"));
        }

        AgingSalesmanSummary s = agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null);
        assertEquals(200, s.getRows().size(), "展示截断到 200 行");
        assertTrue(s.isTruncated());
        assertEquals(201, s.getTotal().getSalesmanCount(), "业务员数按全量算");
        assertEquals(0, expected.compareTo(s.getTotal().getOutstanding()), "合计按全量算，不因截断变小");
    }

    // ------------------------------------------------------------ T17 未分派独立验证

    @Test
    @DisplayName("T17 未分派桶金额 = 直接 SQL 算的 salesman_id IS NULL 未结合计（不靠 T3 自证）")
    void unassignedBucketMatchesDirectSql() {
        receivable(CUS_A, "111", null, TODAY.minusDays(5), TODAY.plusDays(25));
        receivable(CUS_A, "222", null, TODAY.minusDays(200), TODAY.minusDays(170));
        receivable(CUS_A, "333", SM_ZHANG, TODAY.minusDays(5), TODAY.plusDays(25));

        BigDecimal fromSql = jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount - COALESCE(settled_amount, 0)), 0) FROM fin_receivable "
                        + "WHERE deleted = FALSE AND status <> 'SETTLED' AND salesman_id IS NULL", BigDecimal.class);

        AgingSalesmanRow unassigned = rowOf(agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null), null);
        assertEquals(0, fromSql.compareTo(unassigned.getOutstanding()),
                "未分派行必须等于直接 SQL 的口径：SQL=" + fromSql + "，表=" + unassigned.getOutstanding());
    }

    // ------------------------------------------------------------ T18 已结清补录

    @Test
    @DisplayName("T18 已结清应收也允许补录（不判状态），补录后不进账龄也不报错")
    void canAssignSettledReceivable() {
        FinReceivable ar = receivable(CUS_A, "600", null, TODAY.minusDays(90), TODAY.minusDays(60));
        // 账龄靠核销流水重放算未结，只改 settled_amount 列不生效（M50 口径③）——必须插流水
        FinSettlement st = new FinSettlement();
        st.setSettleType("RECEIVE");
        st.setTargetId(ar.getId());
        st.setAmount(new BigDecimal("600"));
        st.setSettleDate(TODAY.minusDays(80));
        st.setMethod("BANK");
        st.setStatus(FinSettlement.STATUS_NORMAL);
        st.setDocNo("SJ-SM-" + DOC_SEQ.incrementAndGet());
        settlementMapper.insert(st);
        jdbc.update("UPDATE fin_receivable SET status = 'SETTLED', settled_amount = amount WHERE id = ?", ar.getId());

        assertDoesNotThrow(() -> arapService.assignSalesman(ar.getId(), SM_ZHANG));
        assertEquals(SM_ZHANG, receivableMapper.selectById(ar.getId()).getSalesmanId());

        AgingSalesmanSummary s = agingService.bySalesman(TODAY, "BIZ_DATE", null, null, null);
        assertTrue(s.getRows().isEmpty(), "已结清的单不进账龄");
    }

    // ------------------------------------------------------------ 夹具

    private void seedUsers() {
        insertUser(SM_ZHANG, "sm_zhang", "张伟");
        insertUser(SM_LI, "sm_li", "李娜");
    }

    /** 幂等插入：sys_user 在 KEEP_TABLES 里，跨测试类不清（坑 28），已存在就跳过 */
    private void insertUser(Long id, String username, String realName) {
        jdbc.update("INSERT INTO sys_user (id, tenant_id, username, password, real_name, status, deleted, version) "
                        + "SELECT ?, 1, ?, '$2a$10$abcdefghijklmnopqrstuv', ?, 'ENABLED', FALSE, 0 "
                        + "WHERE NOT EXISTS (SELECT 1 FROM sys_user WHERE id = ?)",
                id, username, realName, id);
    }

    private void setUserStatus(Long id, String status) {
        jdbc.update("UPDATE sys_user SET status = ? WHERE id = ?", status, id);
    }

    private void seedMasterData() {
        if (customerMapper.selectById(CUS_A) == null) {
            customerMapper.insert(customer(CUS_A, "SALESMAN-CUS-A", "快照客户A"));
        }
        if (customerMapper.selectById(CUS_B) == null) {
            customerMapper.insert(customer(CUS_B, "SALESMAN-CUS-B", "快照客户B"));
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            BaseMaterial m = new BaseMaterial();
            m.setId(MATERIAL);
            m.setCode("SALESMAN-MAT");
            m.setName("业务员测试物料");
            m.setUnit("PCS");
            m.setStatus("ENABLED");
            m.setDeleted(false);
            materialMapper.insert(m);
        }
        if (warehouseMapper.selectById(WAREHOUSE) == null) {
            BaseWarehouse w = new BaseWarehouse();
            w.setId(WAREHOUSE);
            w.setCode("SALESMAN-WH");
            w.setName("业务员测试仓");
            w.setStatus("ENABLED");
            w.setDeleted(false);
            warehouseMapper.insert(w);
        }
    }

    private void cleanFixtures() {
        jdbc.update("DELETE FROM sales_delivery_item WHERE delivery_id IN "
                + "(SELECT id FROM sales_delivery WHERE customer_id IN (?, ?))", CUS_A, CUS_B);
        jdbc.update("DELETE FROM sales_delivery WHERE customer_id IN (?, ?)", CUS_A, CUS_B);
        jdbc.update("DELETE FROM sales_order_item WHERE order_id IN "
                + "(SELECT id FROM sales_order WHERE customer_id IN (?, ?))", CUS_A, CUS_B);
        jdbc.update("DELETE FROM sales_order WHERE customer_id IN (?, ?)", CUS_A, CUS_B);
        jdbc.update("DELETE FROM fin_receivable WHERE customer_id IN (?, ?)", CUS_A, CUS_B);
        jdbc.update("DELETE FROM inv_transaction WHERE material_id = ?", MATERIAL);
        jdbc.update("DELETE FROM inv_stock WHERE material_id = ?", MATERIAL);
        inventoryService.increase(MATERIAL, WAREHOUSE, new BigDecimal("10000"), new BigDecimal("5"),
                "PUR_IN", "SALESMAN-SEED", 1L, "SALESMAN-INIT");
        // 客户归属回默认：别的用例改过
        setCustomerSalesman(CUS_A, null);
        setCustomerSalesman(CUS_B, null);
    }

    private BaseCustomer customer(Long id, String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditDays(30);
        return c;
    }

    private void setCustomerSalesman(Long customerId, Long salesmanId) {
        jdbc.update("UPDATE base_customer SET salesman_id = ? WHERE id = ?", salesmanId, customerId);
    }

    private FinReceivable receivable(Long customerId, String amount, Long salesmanId,
                                     LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customerId);
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-SM-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        req.setSalesmanId(salesmanId);
        return arapService.ensureReceivable(req);
    }

    private SalesOrderRequest orderRequest(Long customerId, Long salesmanId) {
        SalesOrderRequest req = new SalesOrderRequest();
        req.setCustomerId(customerId);
        req.setOrderDate(TODAY);
        req.setSalesmanId(salesmanId);
        SalesOrderRequest.Item item = new SalesOrderRequest.Item();
        item.setMaterialId(MATERIAL);
        item.setQuantity(new BigDecimal("10"));
        item.setPrice(new BigDecimal("10"));
        req.setItems(List.of(item));
        return req;
    }

    private SalesOrder approvedOrder(Long customerId, Long salesmanId) {
        SalesOrder order = salesOrderService.create(orderRequest(customerId, salesmanId));
        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());
        return salesOrderService.detail(order.getId()).getOrder();
    }

    private SalesDelivery newDelivery(SalesOrder order, String qty) {
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WAREHOUSE);
        req.setDeliveryDate(TODAY);
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(firstItem(order.getId()).getId());
        item.setQuantity(new BigDecimal(qty));
        req.setItems(List.of(item));
        return deliveryService.create(req);
    }

    private SalesOrderItem firstItem(Long orderId) {
        return orderItemMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SalesOrderItem>()
                        .eq(SalesOrderItem::getOrderId, orderId)).get(0);
    }

    private Long salesmanOfDelivery(SalesDelivery delivery) {
        return jdbc.queryForObject("SELECT salesman_id FROM fin_receivable "
                + "WHERE biz_type = 'SALES_DELIVERY' AND biz_id = ? AND deleted = FALSE", Long.class, delivery.getId());
    }

    private AgingSalesmanRow rowOf(AgingSalesmanSummary s, Long salesmanId) {
        List<AgingSalesmanRow> hit = new ArrayList<>();
        for (AgingSalesmanRow r : s.getRows()) {
            if (salesmanId == null ? r.getSalesmanId() == null : salesmanId.equals(r.getSalesmanId())) {
                hit.add(r);
            }
        }
        assertEquals(1, hit.size(), "账龄表里应当恰好有一行业务员 " + salesmanId);
        return hit.get(0);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual.toPlainString());
    }
}
