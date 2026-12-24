package com.yichen;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSerial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSerialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.SerialService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.report.dto.SerialRow;
import com.yichen.report.dto.SerialSearchRow;
import com.yichen.report.dto.SerialSearchPage;
import com.yichen.report.service.SerialTraceService;
import com.yichen.sales.dto.DeliveryRequest;
import com.yichen.sales.dto.SalesOrderRequest;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.service.SalesDeliveryService;
import com.yichen.sales.service.SalesOrderService;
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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 序列号全链追溯报表（M71，{@code docs/serial-trace-report-design.md}）。
 *
 * <p>锁的是四件事：<b>状态派生只有一个口径</b>（Java 分支与 SQL CASE 由例 14 交叉断言）、
 * <b>「本单动作」与「全局现状」不能互相替代</b>（例 1/3/4 各看一面）、
 * <b>汇总跟着筛选走</b>（例 13/16，与存货估值表刻意相反）、
 * <b>批次物料不能混进序列号追溯</b>（例 5/6/19 的口径）。</p>
 *
 * <p>造数分两档：与「客户名/供应商名」有关的（例 1/2）走真实单据链路，
 * 其余直接写 {@code inv_stock} + {@code inv_transaction}——报表读的就是这两张表，
 * 而「流水怎么来的」在别的里程碑已经锁过了，这里再造一遍订单只会让用例变慢。</p>
 */
class SerialTraceReportTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 883101L;
    private static final Long CUSTOMER = 883102L;
    private static final Long WH1 = 883103L;
    private static final Long WH2 = 883104L;
    private static final Long SERIAL_MAT = 883105L;
    private static final Long LOT_MAT = 883106L;

    @Autowired private SerialTraceService traceService;
    @Autowired private SerialService serialService;
    @Autowired private PurchaseOrderService purchaseOrderService;
    @Autowired private PurchaseReceiveService purchaseReceiveService;
    @Autowired private SalesOrderService salesOrderService;
    @Autowired private SalesDeliveryService salesDeliveryService;

    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseSerialMapper serialMapper;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseCustomerMapper customerMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("report:analysis"),
                        new SimpleGrantedAuthority("sales:order"),
                        new SimpleGrantedAuthority("sales:order:audit"),
                        new SimpleGrantedAuthority("sales:delivery"),
                        new SimpleGrantedAuthority("sales:delivery:audit"),
                        new SimpleGrantedAuthority("purchase:order"),
                        new SimpleGrantedAuthority("purchase:order:audit"),
                        new SimpleGrantedAuthority("purchase:receive"),
                        new SimpleGrantedAuthority("purchase:receive:audit"),
                        new SimpleGrantedAuthority("base:serial"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 按单据反查（例 1~6）

    @Test
    @DisplayName("1 出库单反查：本单动作是销售出库、给客户名；全局现状也是它（已售出），在库为 0")
    void byDocSalesDelivery() {
        receiveViaApi("SN-TR-A");
        String deliveryDocNo = deliverViaApi("SN-TR-A");

        SerialSearchPage page = traceService.searchByDoc(deliveryDocNo, null, null, 1, 20);

        assertEquals(1, page.getTotal());
        SerialRow row = page.getRows().get(0);
        assertEquals("SN-TR-A", row.getSerialNo());
        assertEquals("SALE_OUT", row.getDocTransType());
        assertEquals("销售出库", row.getDocTransTypeName());
        assertEquals("OUT", row.getDocDirection(), "方向按类型判断，不看数量符号");
        assertEquals("追溯测试客户", row.getDocPartnerName());
        assertDecimal("0", row.getOnHandQty());
        assertEquals("SOLD", row.getStatus());
        assertEquals("已售出", row.getStatusName());
        assertEquals(deliveryDocNo, row.getLastDocNo());
    }

    @Test
    @DisplayName("2 收货单反查：本单动作是采购入库、给供应商名；仍在库、有仓库名")
    void byDocPurchaseReceive() {
        PurchaseReceive receive = receiveViaApi("SN-TR-B");

        SerialSearchPage page = traceService.searchByDoc(receive.getDocNo(), null, null, 1, 20);

        assertEquals(1, page.getTotal());
        SerialRow row = page.getRows().get(0);
        assertEquals("PUR_IN", row.getDocTransType());
        assertEquals("IN", row.getDocDirection());
        assertEquals("追溯测试供应商", row.getDocPartnerName());
        assertEquals("IN_STOCK", row.getStatus());
        assertDecimal("1", row.getOnHandQty());
        assertEquals("追溯测试仓", row.getOnHandWarehouse());
    }

    @Test
    @DisplayName("3 工单反查：领料流水挂工单号，状态按「最后一条流水」判成已投料，在库为 0")
    void byDocWorkOrderIssue() {
        seedIn("SN-TR-C", SERIAL_MAT);
        issueToWorkOrder("SN-TR-C", "WO-TR-001");

        SerialSearchPage page = traceService.searchByDoc("WO-TR-001", null, null, 1, 20);

        assertEquals(1, page.getTotal());
        SerialRow row = page.getRows().get(0);
        assertEquals("MES_OUT", row.getDocTransType());
        assertEquals("领料出库", row.getDocTransTypeName());
        assertEquals("OUT", row.getDocDirection());
        assertNull(row.getDocPartnerName(), "工单没有往来单位，别硬塞一个");
        assertEquals("CONSUMED", row.getStatus());
        assertDecimal("0", row.getOnHandQty());
    }

    @Test
    @DisplayName("4 处置单反查：报废件能查到，本单动作是序列号报废、状态已报废（D13：报废件是追责核心对象）")
    void byDocDisposal() {
        seedIn("SN-TR-D", SERIAL_MAT);
        scrap("SN-TR-D", "SD-TR-001");

        SerialSearchPage page = traceService.searchByDoc("SD-TR-001", null, null, 1, 20);

        assertEquals(1, page.getTotal());
        SerialRow row = page.getRows().get(0);
        assertEquals("SERIAL_SCRAP", row.getDocTransType());
        assertEquals("OUT", row.getDocDirection());
        assertEquals("DISPOSED", row.getStatus(), "报废与普通出库要分开：DISPOSED ≠ SCRAPPED");
        assertEquals("已报废", row.getStatusName());
        assertEquals("SD-TR-001", row.getLastDocNo());
    }

    @Test
    @DisplayName("5 不存在的单号：total=0、空行，不抛异常（「单据不存在」与「单里没有序列号」是同一句话）")
    void byDocUnknownDoc() {
        SerialSearchPage page = traceService.searchByDoc("SO-NOT-EXIST-999", null, null, 1, 20);

        assertEquals(0, page.getTotal());
        assertTrue(page.getRows().isEmpty());
        assertEquals(0, page.getSummary().getTotal());
    }

    @Test
    @DisplayName("6 批次物料的单据：空结果（批号不能当成序列号查）")
    void byDocIgnoresLotMaterial() {
        seedIn("LOT-TR-001", LOT_MAT);
        seedTx(LOT_MAT, "PUR_IN", "PURCHASE_RECEIVE", "PR-LOT-001", "1", WH1, "LOT-TR-001", null);

        SerialSearchPage page = traceService.searchByDoc("PR-LOT-001", null, null, 1, 20);

        assertEquals(0, page.getTotal(), "tracking=LOT 的 batch_no 是批号，不是序列号");
    }

    // ------------------------------------------------------------ 按物料 / 关键字（例 7~12）

    @Test
    @DisplayName("7 按物料查：在库 / 已售 / 报废 三件各给对状态")
    void searchByMaterialStatuses() {
        seedIn("SN-TR-E1", SERIAL_MAT);
        seedIn("SN-TR-E2", SERIAL_MAT);
        sellOut("SN-TR-E2", "SD-TR-E2");
        seedIn("SN-TR-E3", SERIAL_MAT);
        scrap("SN-TR-E3", "SD-TR-E3");

        SerialSearchPage page = traceService.search(SERIAL_MAT, null, null, null, 1, 50);

        assertEquals(3, page.getTotal());
        assertEquals("IN_STOCK", statusOf(page, "SN-TR-E1"));
        assertEquals("SOLD", statusOf(page, "SN-TR-E2"));
        assertEquals("DISPOSED", statusOf(page, "SN-TR-E3"));
    }

    @Test
    @DisplayName("8 状态筛选 IN_STOCK：只回在库件，且 summary 跟着筛（例 13 的同一口径）")
    void searchStatusInStock() {
        seedIn("SN-TR-F1", SERIAL_MAT);
        seedIn("SN-TR-F2", SERIAL_MAT);
        sellOut("SN-TR-F2", "SD-TR-F2");

        SerialSearchPage page = traceService.search(SERIAL_MAT, null, "IN_STOCK", null, 1, 50);

        assertEquals(1, page.getTotal());
        assertEquals("SN-TR-F1", page.getRows().get(0).getSerialNo());
        assertEquals(1, page.getSummary().getInStock());
        assertEquals(0, page.getSummary().getSold());
    }

    @Test
    @DisplayName("9 状态筛选 DISPOSED：只回报废件（与 SCRAPPED 已出库不串）")
    void searchStatusDisposed() {
        seedIn("SN-TR-G1", SERIAL_MAT);
        seedIn("SN-TR-G2", SERIAL_MAT);
        scrap("SN-TR-G1", "SD-TR-G1");
        checkOutLoss("SN-TR-G2", "CK-TR-G2");

        SerialSearchPage disposed = traceService.search(SERIAL_MAT, null, "DISPOSED", null, 1, 50);
        assertEquals(1, disposed.getTotal());
        assertEquals("SN-TR-G1", disposed.getRows().get(0).getSerialNo());

        SerialSearchPage scrapped = traceService.search(SERIAL_MAT, null, "SCRAPPED", null, 1, 50);
        assertEquals(1, scrapped.getTotal(), "盘亏算已出库（SCRAPPED），不是报废");
        assertEquals("SN-TR-G2", scrapped.getRows().get(0).getSerialNo());
    }

    @Test
    @DisplayName("10 关键字命中序列号")
    void searchByKeywordSerialNo() {
        seedIn("SN-TR-HIT-1", SERIAL_MAT);
        seedIn("SN-TR-OTHER-2", SERIAL_MAT);

        SerialSearchPage page = traceService.search(null, "HIT-1", null, null, 1, 50);

        assertEquals(1, page.getTotal());
        assertEquals("SN-TR-HIT-1", page.getRows().get(0).getSerialNo());
    }

    @Test
    @DisplayName("11 关键字命中物料编码 / 名称")
    void searchByKeywordMaterialCode() {
        seedIn("SN-TR-I1", SERIAL_MAT);
        seedIn("SN-TR-I2", LOT_MAT);

        SerialSearchPage page = traceService.search(null, "TR-MAT", null, null, 1, 50);

        assertEquals(1, page.getTotal(), "只命中 tracking=SERIAL 的物料");
        assertEquals("SN-TR-I1", page.getRows().get(0).getSerialNo());
    }

    @Test
    @DisplayName("12 分页：total 是全量、第二页与第一页不重叠、pageSize=500 被 clamp 成 200")
    void searchPaging() {
        for (int i = 1; i <= 25; i++) {
            seedIn(String.format("SN-TR-P%02d", i), SERIAL_MAT);
        }

        SerialSearchPage first = traceService.search(SERIAL_MAT, null, null, null, 1, 20);
        assertEquals(25, first.getTotal());
        assertEquals(20, first.getRows().size());
        assertEquals(20, first.getSummary().getPageSize());

        SerialSearchPage second = traceService.search(SERIAL_MAT, null, null, null, 2, 20);
        assertEquals(25, second.getTotal());
        assertEquals(5, second.getRows().size());
        List<String> firstNos = first.getRows().stream().map(SerialRow::getSerialNo).toList();
        for (SerialRow row : second.getRows()) {
            assertTrue(!firstNos.contains(row.getSerialNo()), "第二页不该重复第一页的行：" + row.getSerialNo());
        }

        SerialSearchPage huge = traceService.search(SERIAL_MAT, null, null, null, 1, 500);
        assertEquals(200, huge.getSummary().getPageSize(), "上限 200，挡住手工改 URL 传 5000");
    }

    // ------------------------------------------------------------ 汇总与一致性（例 13~16）

    @Test
    @DisplayName("13 汇总跟筛选走：筛 IN_STOCK 后 inStock==total、sold==0")
    void summaryFollowsFilter() {
        seedIn("SN-TR-J1", SERIAL_MAT);
        seedIn("SN-TR-J2", SERIAL_MAT);
        sellOut("SN-TR-J2", "SD-TR-J2");

        SerialSearchPage page = traceService.search(SERIAL_MAT, null, "IN_STOCK", null, 1, 20);

        assertEquals(page.getTotal(), page.getSummary().getInStock());
        assertEquals(0, page.getSummary().getSold());
    }

    @Test
    @DisplayName("14 状态与正查一致：同一号 search.status == trace.status（Java 分支与 SQL CASE 的护栏）")
    void statusConsistentWithTrace() {
        seedIn("SN-TR-K1", SERIAL_MAT);
        seedIn("SN-TR-K2", SERIAL_MAT);
        sellOut("SN-TR-K2", "SD-TR-K2");
        seedIn("SN-TR-K3", SERIAL_MAT);
        scrap("SN-TR-K3", "SD-TR-K3");

        for (String no : List.of("SN-TR-K1", "SN-TR-K2", "SN-TR-K3")) {
            SerialSearchPage page = traceService.search(null, no, null, null, 1, 20);
            assertEquals(1, page.getTotal(), no);
            assertEquals(traceService.trace(no).getStatus(), page.getRows().get(0).getStatus(),
                    "两条派生路径必须同结论：" + no);
        }
    }

    @Test
    @DisplayName("15 检验结论筛选：FAILED 只回不合格件，且在库量照常给")
    void inspectionFilter() {
        seedIn("SN-TR-L1", SERIAL_MAT);
        seedIn("SN-TR-L2", SERIAL_MAT);
        Long okId = serialId("SN-TR-L1");
        Long badId = serialId("SN-TR-L2");
        serialService.judgeInspection(okId, "PASSED", "IQC 合格");
        serialService.judgeInspection(badId, "FAILED", "IQC 划伤");
        // 判不合格会自动冻结，冻结不影响在库量与报表可见性
        assertEquals("FROZEN", serialMapper.selectById(badId).getStatus());

        SerialSearchPage page = traceService.search(SERIAL_MAT, null, null, "FAILED", 1, 20);

        assertEquals(1, page.getTotal());
        assertEquals("SN-TR-L2", page.getRows().get(0).getSerialNo());
        assertEquals("FAILED", page.getRows().get(0).getInspectionStatus());
        assertDecimal("1", page.getRows().get(0).getOnHandQty(), "冻住不等于出库，在库量照给");
        assertEquals(1, page.getSummary().getFailed());
    }

    @Test
    @DisplayName("16 分项之和 == total（六个状态把全集分完，unknown 也在内）")
    void summaryPartsAddUp() {
        seedIn("SN-TR-M1", SERIAL_MAT);
        seedIn("SN-TR-M2", SERIAL_MAT);
        sellOut("SN-TR-M2", "SD-TR-M2");
        seedIn("SN-TR-M3", SERIAL_MAT);
        scrap("SN-TR-M3", "SD-TR-M3");
        seedIn("SN-TR-M4", SERIAL_MAT);
        issueToWorkOrder("SN-TR-M4", "WO-TR-004");
        seedIn("SN-TR-M5", SERIAL_MAT);
        checkOutLoss("SN-TR-M5", "CK-TR-M5");

        SerialSearchPage page = traceService.search(SERIAL_MAT, null, null, null, 1, 50);
        var s = page.getSummary();

        assertEquals(5, page.getTotal());
        assertEquals(page.getTotal(),
                s.getInStock() + s.getSold() + s.getConsumed() + s.getDisposed() + s.getOut() + s.getUnknown(),
                "六个状态必须把全集分完，分不完就是派生漏了一支");
    }

    // ------------------------------------------------------------ 入参与成对口径（例 17~19）

    @Test
    @DisplayName("17 物料与关键字都空：10001（无条件的全表扫不该被报表放出来）")
    void searchRequiresMaterialOrKeyword() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> traceService.search(null, "   ", null, null, 1, 20));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("18 单据号为空：10001")
    void byDocRequiresDocNo() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> traceService.searchByDoc("  ", null, null, 1, 20));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("19 调拨单成对：同一张单两行（转出 + 转入），方向各不相同，total=2")
    void byDocTransferPairShowsTwoRows() {
        seedIn("SN-TR-N1", SERIAL_MAT);
        transfer("SN-TR-N1", "TR-TR-001");

        SerialSearchPage page = traceService.searchByDoc("TR-TR-001", null, null, 1, 20);

        assertEquals(2, page.getTotal(), "一张调拨单同一号会出现两条流水（D4）");
        List<String> directions = page.getRows().stream().map(SerialRow::getDocDirection).sorted().toList();
        assertEquals(List.of("IN", "OUT"), directions);
        for (SerialRow row : page.getRows()) {
            assertEquals("IN_STOCK", row.getStatus(), "调拨不改变在库总量，状态仍是在库");
        }
    }

    @Test
    @DisplayName("20 按客户反查不带关键字：正常返回，且批次物料不进序列号清单")
    void byCustomerWithoutKeyword() {
        receiveViaApi("SN-TR-O1");
        String docNo = deliverViaApi("SN-TR-O1");
        Long deliveryId = jdbc.queryForObject(
                "SELECT id FROM sales_delivery WHERE doc_no = ?", Long.class, docNo);
        // 同一张出库单里再来一条批次物料的流水：它不是序列号，不该出现在「这个客户买过哪些序列号」里
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, material_id, warehouse_id, batch_no, "
                        + "trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, status, deleted) "
                        + "VALUES (?, 1, ?, ?, 'LOT-SOLD-1', 'SALE_OUT', 'SALES_DELIVERY', ?, ?, -1, 5, 0, 'ENABLED', FALSE)",
                IdWorker.getId(), LOT_MAT, WH1, deliveryId, docNo);

        List<SerialSearchRow> rows = traceService.searchByCustomer(CUSTOMER, null, 10);

        assertEquals(1, rows.size(), "keyword 为 null 时 PG 推不出参数类型曾直接 500；批次物料也不该进来");
        assertTrue(rows.stream().noneMatch(r -> "LOT-SOLD-1".equals(r.getSerialNo())));
    }

    // ------------------------------------------------------------ 造数辅助

    /** 走真实单据链路入库 1 件（PUR_IN + 库存 + 档案） */
    private PurchaseReceive receiveViaApi(String serialNo) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item orderItem = new PurchaseOrderRequest.Item();
        orderItem.setMaterialId(SERIAL_MAT);
        orderItem.setQuantity(BigDecimal.ONE);
        orderItem.setPrice(new BigDecimal("10"));
        orderReq.setItems(new ArrayList<>(List.of(orderItem)));
        PurchaseOrder order = purchaseOrderService.create(orderReq);
        purchaseOrderService.submit(order.getId());
        purchaseOrderService.approve(order.getId());

        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_order_item WHERE order_id = ? ORDER BY id LIMIT 1",
                Long.class, order.getId());
        ReceiveRequest req = new ReceiveRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH1);
        req.setReceiveDate(LocalDate.now());
        ReceiveRequest.Item item = new ReceiveRequest.Item();
        item.setOrderItemId(orderItemId);
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos(serialNo);
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReceive receive = purchaseReceiveService.create(req);
        purchaseReceiveService.approve(receive.getId());
        return receive;
    }

    /** 走真实单据链路卖出 1 件，返回出库单号 */
    private String deliverViaApi(String serialNo) {
        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(CUSTOMER);
        orderReq.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item orderItem = new SalesOrderRequest.Item();
        orderItem.setMaterialId(SERIAL_MAT);
        orderItem.setQuantity(BigDecimal.ONE);
        orderItem.setPrice(new BigDecimal("30"));
        orderReq.setItems(new ArrayList<>(List.of(orderItem)));
        SalesOrder order = salesOrderService.create(orderReq);
        salesOrderService.submit(order.getId());
        salesOrderService.approve(order.getId());

        Long orderItemId = jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1",
                Long.class, order.getId());
        DeliveryRequest req = new DeliveryRequest();
        req.setOrderId(order.getId());
        req.setWarehouseId(WH1);
        req.setDeliveryDate(LocalDate.now());
        DeliveryRequest.Item item = new DeliveryRequest.Item();
        item.setOrderItemId(orderItemId);
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos(serialNo);
        req.setItems(new ArrayList<>(List.of(item)));
        SalesDelivery delivery = salesDeliveryService.create(req);
        salesDeliveryService.approve(delivery.getId());
        return delivery.getDocNo();
    }

    /** 直接造「在库 1 件」：档案 + 台账 + 一条 PUR_IN 流水（例 7 起大量造数用这个，别把单证链路重复跑 25 遍） */
    private void seedIn(String serialNo, Long materialId) {
        BaseSerial serial = new BaseSerial();
        serial.setTenantId(1L);
        serial.setMaterialId(materialId);
        serial.setSerialNo(serialNo);
        serial.setInspectionStatus("NONE");
        serial.setStatus("ACTIVE");
        serialMapper.insert(serial);
        seedStock(materialId, WH1, serialNo, "1", "10");
        seedTx(materialId, "PUR_IN", "PURCHASE_RECEIVE", "PR-SEED-" + serialNo, "1", WH1, serialNo, null);
    }

    private void sellOut(String serialNo, String docNo) {
        reduceStock(serialNo, "1");
        seedTx(SERIAL_MAT, "SALE_OUT", "SALES_DELIVERY", docNo, "-1", WH1, serialNo, null);
    }

    private void scrap(String serialNo, String docNo) {
        reduceStock(serialNo, "1");
        seedTx(SERIAL_MAT, "SERIAL_SCRAP", "INV_SERIAL_DISPOSAL", docNo, "-1", WH1, serialNo, "88");
        // 报废的档案终态由处置单落，这里直接用 SQL 对齐（报表只读 inv_transaction + inv_stock + base_serial）
        jdbc.update("UPDATE base_serial SET status = 'SCRAPPED', status_reason = '报废' WHERE id = ?",
                serialId(serialNo));
    }

    private void issueToWorkOrder(String serialNo, String workOrderNo) {
        reduceStock(serialNo, "1");
        seedTx(SERIAL_MAT, "MES_OUT", "MES_WORK_ORDER", workOrderNo, "-1", WH1, serialNo, null);
    }

    private void checkOutLoss(String serialNo, String docNo) {
        reduceStock(serialNo, "1");
        seedTx(SERIAL_MAT, "CHECK_OUT", "INVENTORY_CHECK", docNo, "-1", WH1, serialNo, null);
    }

    /** 调拨一对：WH1 出、WH2 入；台账同步搬一次，保证在库总量不变 */
    private void transfer(String serialNo, String docNo) {
        jdbc.update("UPDATE inv_stock SET quantity = 0 WHERE batch_no = ? AND material_id = ? AND deleted = FALSE",
                serialNo, SERIAL_MAT);
        seedStock(SERIAL_MAT, WH2, serialNo, "1", "0");
        seedTx(SERIAL_MAT, "TRANSFER_OUT", "INV_TRANSFER", docNo, "-1", WH1, serialNo, null);
        seedTx(SERIAL_MAT, "TRANSFER_IN", "INV_TRANSFER", docNo, "1", WH2, serialNo, null);
    }

    private void reduceStock(String serialNo, String qty) {
        jdbc.update("UPDATE inv_stock SET quantity = quantity - ? WHERE batch_no = ? "
                + "AND material_id = ? AND deleted = FALSE", new BigDecimal(qty), serialNo, SERIAL_MAT);
    }

    private void seedStock(Long materialId, Long warehouseId, String serialNo, String qty, String costPrice) {
        jdbc.update("INSERT INTO inv_stock (id, tenant_id, material_id, warehouse_id, batch_no, quantity, "
                        + "locked_qty, cost_price, status, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, ?, 'ENABLED', FALSE)",
                IdWorker.getId(), materialId, warehouseId, serialNo, new BigDecimal(qty),
                new BigDecimal(costPrice));
    }

    private void seedTx(Long materialId, String transType, String bizType, String bizNo, String qty,
                        Long warehouseId, String serialNo, String costAmount) {
        jdbc.update("INSERT INTO inv_transaction (id, tenant_id, doc_no, material_id, warehouse_id, batch_no, "
                        + "trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, status, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, 0, 'ENABLED', FALSE)",
                IdWorker.getId(), bizNo, materialId, warehouseId, serialNo, transType, bizType, bizNo,
                new BigDecimal(qty), costAmount == null ? BigDecimal.ZERO : new BigDecimal(costAmount));
    }

    private Long serialId(String serialNo) {
        Long id = jdbc.queryForObject(
                "SELECT id FROM base_serial WHERE material_id = ? AND serial_no = ? AND deleted = FALSE",
                Long.class, SERIAL_MAT, serialNo);
        assertNotNull(id, "档案没建出来：" + serialNo);
        return id;
    }

    private String statusOf(SerialSearchPage page, String serialNo) {
        return page.getRows().stream().filter(r -> serialNo.equals(r.getSerialNo()))
                .findFirst().map(SerialRow::getStatus).orElseThrow();
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(expected, actual, "");
    }

    private void assertDecimal(String expected, BigDecimal actual, String message) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                message + "（期望 " + expected + "，实际 " + actual + "）");
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("TR-SUP");
            supplier.setName("追溯测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("TR-CUS");
            customer.setName("追溯测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditLimit(new BigDecimal("1000000"));
            customer.setCreditCheck("WARN");
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(SERIAL_MAT) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(SERIAL_MAT);
            material.setCode("TR-MAT");
            material.setName("追溯测试整机");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setTracking("SERIAL");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (materialMapper.selectById(LOT_MAT) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(LOT_MAT);
            material.setCode("TR-LOT-MAT");
            material.setName("追溯测试批次料");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setTracking("LOT");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WH1) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WH1);
            warehouse.setCode("TR-WH1");
            warehouse.setName("追溯测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
        if (warehouseMapper.selectById(WH2) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WH2);
            warehouse.setCode("TR-WH2");
            warehouse.setName("追溯测试二仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
