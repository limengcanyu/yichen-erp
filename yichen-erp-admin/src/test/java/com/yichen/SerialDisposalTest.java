package com.yichen;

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
import com.yichen.inventory.dto.SerialDisposalCandidate;
import com.yichen.inventory.dto.SerialDisposalRequest;
import com.yichen.inventory.entity.InvSerialDisposal;
import com.yichen.inventory.service.InventoryService;
import com.yichen.inventory.service.SerialDisposalService;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
import com.yichen.purchase.service.PurchaseReturnService;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 序列号处置单（M70，{@code docs/serial-disposal-design.md}）。
 *
 * <p>锁的是两条终局语义：<b>报废</b>真出库（专用流水 SERIAL_SCRAP + 借 6602/贷 1405 + 档案 SCRAPPED 终态）、
 * <b>让步接收</b>只放行（不动库存、结论仍 FAILED）；以及三条边界：已报废件任何出库/盘亏都拦、
 * 只有不合格件能进单、同号不能两张在途单。</p>
 */
class SerialDisposalTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 883101L;
    private static final Long CUSTOMER = 883102L;
    private static final Long WH1 = 883103L;
    private static final Long WH2 = 883105L;
    private static final Long SERIAL_MAT = 883104L;

    @Autowired private SerialDisposalService disposalService;
    @Autowired private SerialService serialService;
    @Autowired private InventoryService inventoryService;
    @Autowired private PurchaseOrderService purchaseOrderService;
    @Autowired private PurchaseReceiveService purchaseReceiveService;
    @Autowired private PurchaseReturnService purchaseReturnService;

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
                        new SimpleGrantedAuthority("inv:disposal"),
                        new SimpleGrantedAuthority("inv:disposal:edit"),
                        new SimpleGrantedAuthority("inv:disposal:audit"),
                        new SimpleGrantedAuthority("inv:stock"),
                        new SimpleGrantedAuthority("purchase:order"),
                        new SimpleGrantedAuthority("purchase:order:audit"),
                        new SimpleGrantedAuthority("purchase:receive"),
                        new SimpleGrantedAuthority("purchase:receive:audit"),
                        new SimpleGrantedAuthority("purchase:return"),
                        new SimpleGrantedAuthority("purchase:return:audit"),
                        new SimpleGrantedAuthority("base:serial"))));
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 报废（例 1~4）

    @Test
    @DisplayName("1 报废审核：库存归零、流水 SERIAL_SCRAP 一条、档案 SCRAPPED 且原因含单号")
    void scrapApproved() {
        String sn = "SN-DP-A";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-101 主板裂纹");
        assertDecimal("1", qtyOf(sn));

        InvSerialDisposal doc = scrap(sn);
        disposalService.approve(doc.getId());

        assertEquals("APPROVED", disposalMapper.selectById(doc.getId()).getStatus());
        assertDecimal("0", qtyOf(sn), "报废必须真的出库");
        assertEquals(1, txCount("SERIAL_SCRAP"), "流水类型必须是专用类型，不能混进 OTHER_OUT");
        BaseSerial after = serialMapper.selectById(serialId);
        assertEquals("SCRAPPED", after.getStatus());
        assertTrue(after.getStatusReason().contains(doc.getDocNo()), after.getStatusReason());
        assertTrue(after.getStatusReason().startsWith("报废："), after.getStatusReason());
        assertEquals("FAILED", after.getInspectionStatus(), "报废不改结论：结论是历史事实");
    }

    @Test
    @DisplayName("2 报废凭证：借 6602 / 贷 1405，金额 = 流水 cost_amount，biz_id = 单 id")
    void scrapVoucher() {
        String sn = "SN-DP-B";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-102 外壳变形");
        InvSerialDisposal doc = scrap(sn);
        disposalService.approve(doc.getId());

        Map<String, Object> voucher = jdbc.queryForMap(
                "SELECT id, total_debit FROM fin_voucher WHERE biz_type = ? AND biz_id = ? AND deleted = FALSE",
                "INV_SERIAL_DISPOSAL", doc.getId());
        assertEquals(0, new BigDecimal("10").compareTo((BigDecimal) voucher.get("total_debit")),
                "入库价 10 × 1 件，报废金额就是结存成本");
        long voucherId = ((Number) voucher.get("id")).longValue();
        assertLines(voucherId, Map.of("6602", "10.00", "1405", "-10.00"));
    }

    @Test
    @DisplayName("3 报废后该号再出库：30006，文案含「已报废」与处置单号")
    void scrappedCannotBeIssued() {
        String sn = "SN-DP-C";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-103 划伤");
        InvSerialDisposal doc = scrap(sn);
        disposalService.approve(doc.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> inventoryService.decreaseTx(SERIAL_MAT, WH1, sn, BigDecimal.ONE,
                        "SALE_OUT", "SALES_DELIVERY", null, null));
        assertEquals(ErrorCode.SERIAL_FROZEN.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已报废"), ex.getMessage());
        assertTrue(ex.getMessage().contains(doc.getDocNo()), ex.getMessage());
    }

    @Test
    @DisplayName("4 报废后手工冻结/解冻：10001（终态不许改）")
    void scrappedStatusLocked() {
        String sn = "SN-DP-D";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-104 锈蚀");
        InvSerialDisposal doc = scrap(sn);
        disposalService.approve(doc.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> serialService.changeStatus(serialId, "ACTIVE", "想解冻"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已报废"), ex.getMessage());
        assertEquals("SCRAPPED", serialMapper.selectById(serialId).getStatus());
        assertNotNull(doc.getDocNo());
    }

    // ---------------------------------------------------------------- 让步接收（例 5~6）

    @Test
    @DisplayName("5 让步接收审核：库存不变、档案 ACTIVE、结论仍 FAILED、原因含单号")
    void concedeApproved() {
        String sn = "SN-DP-E";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-105 外观轻微划痕");
        assertDecimal("1", qtyOf(sn));

        InvSerialDisposal doc = createDoc("CONCEDE", sn, "技术部特批：客户同意让步接收");
        disposalService.approve(doc.getId());

        assertDecimal("1", qtyOf(sn), "让步接收不动库存");
        assertEquals(0, txCount("SERIAL_SCRAP"), "让步接收不产生流水");
        BaseSerial after = serialMapper.selectById(serialId);
        assertEquals("ACTIVE", after.getStatus(), "让步接收就是放行");
        assertEquals("FAILED", after.getInspectionStatus(), "放行不等于翻案");
        assertTrue(after.getStatusReason().contains(doc.getDocNo()), after.getStatusReason());
        assertTrue(after.getStatusReason().startsWith("让步接收："), after.getStatusReason());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = 'INV_SERIAL_DISPOSAL' AND deleted = FALSE",
                Integer.class), "让步接收不记账");
        assertEquals(0, BigDecimal.ZERO.compareTo(disposalService.detail(doc.getId()).getTotalCostAmount()));
    }

    @Test
    @DisplayName("6 让步接收后可正常销售出库（证明放行生效）")
    void concedeAllowsDelivery() {
        String sn = "SN-DP-F";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-106 包装破损，机器正常");
        InvSerialDisposal doc = createDoc("CONCEDE", sn, "包装破损不影响使用，让步接收");
        disposalService.approve(doc.getId());

        inventoryService.decreaseTx(SERIAL_MAT, WH1, sn, BigDecimal.ONE,
                "SALE_OUT", "SALES_DELIVERY", null, null);
        assertDecimal("0", qtyOf(sn), "放行后能出库");
    }

    // ---------------------------------------------------------------- 入口校验（例 7~8）

    @Test
    @DisplayName("7 非不合格件建单：10001（人工冻结的解冻就行，不需要处置单）")
    void onlyFailedSerials() {
        String sn = "SN-DP-G";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "PASSED", "IQC-107 全项合格");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> createDoc("SCRAP", sn, "想报废一件合格品"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("检验结论不是不合格"), ex.getMessage());
    }

    @Test
    @DisplayName("8 同一件两张在途处置单：第二张 10001 并点名占用单号")
    void serialCannotBeInTwoRunningDocs() {
        String sn = "SN-DP-H";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-108 轴承异响");
        InvSerialDisposal first = createDoc("SCRAP", sn, "报废");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> createDoc("CONCEDE", sn, "让步接收"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains(first.getDocNo()), ex.getMessage());
    }

    // ---------------------------------------------------------------- 库存边界（例 9~11）

    @Test
    @DisplayName("9 处置单仓库里没有这件（件在别的仓）：审核报 30001，档案不被改成 SCRAPPED")
    void wrongWarehouseRejected() {
        String sn = "SN-DP-I";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-109 尺寸超差");

        SerialDisposalRequest req = request("SCRAP", sn, "报废");
        req.setWarehouseId(WH2);
        InvSerialDisposal target = disposalService.create(req);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> disposalService.approve(target.getId()));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode(),
                "件在 WH1、单写 WH2，由 decreaseTx 的可用量校验挡住");
        assertEquals("SCRAPPED".equals(serialMapper.selectById(serialId).getStatus()), false,
                "整单回滚：档案不能先被改成已报废");
        assertEquals("DRAFT", disposalMapper.selectById(target.getId()).getStatus());
        assertEquals(0, txCount("SERIAL_SCRAP"));
    }

    @Test
    @DisplayName("10 报废件已不在库（先正常出库）：审核报 30001")
    void scrappedNotInStock() {
        String sn = "SN-DP-J";
        Long serialId = receiveOne(sn);
        // 先判待检（不拦出库）→ 出库 → 再判不合格 → 建报废单
        serialService.judgeInspection(serialId, "PENDING", "先发货再追溯");
        inventoryService.decreaseTx(SERIAL_MAT, WH1, sn, BigDecimal.ONE,
                "SALE_OUT", "SALES_DELIVERY", null, null);
        serialService.judgeInspection(serialId, "FAILED", "客户反馈故障，追溯判定");

        InvSerialDisposal doc = scrap(sn);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> disposalService.approve(doc.getId()));
        assertEquals(ErrorCode.STOCK_NOT_ENOUGH.getCode(), ex.getCode());
        assertEquals(0, txCount("SERIAL_SCRAP"));
    }

    @Test
    @DisplayName("11 重复审核同一张单：30002，库存与凭证都不多一条")
    void approveTwiceRejected() {
        String sn = "SN-DP-K";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-111 漏液");
        InvSerialDisposal doc = scrap(sn);
        disposalService.approve(doc.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> disposalService.approve(doc.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertEquals(1, txCount("SERIAL_SCRAP"), "第二次审核不能再扣一次库存");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fin_voucher WHERE biz_type = 'INV_SERIAL_DISPOSAL' AND deleted = FALSE",
                Integer.class));
    }

    // ---------------------------------------------------------------- 审批（例 12~13）

    @Test
    @DisplayName("12 审批驳回：REJECTED，库存与档案都不动")
    void rejectedChangesNothing() {
        String sn = "SN-DP-L";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-112 异色");
        InvSerialDisposal doc = scrap(sn);
        // 模拟「已提审」：未配规则时 approve 会直接过账，这里手工把单置成待审批
        jdbc.update("UPDATE inv_serial_disposal SET status = 'SUBMITTED' WHERE id = ?", doc.getId());

        disposalService.reject(doc.getId(), "该批应退供应商，不报废");

        assertEquals("REJECTED", disposalMapper.selectById(doc.getId()).getStatus());
        assertDecimal("1", qtyOf(sn), "驳回不动库存");
        assertEquals("FROZEN", serialMapper.selectById(serialId).getStatus(), "驳回不动档案");
        assertEquals(0, txCount("SERIAL_SCRAP"));
    }

    @Test
    @DisplayName("13 未配规则时审核即过账：不经过 SUBMITTED（老链路不变）")
    void noRuleApprovesDirectly() {
        String sn = "SN-DP-M";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-113 缺件");
        InvSerialDisposal doc = scrap(sn);

        disposalService.approve(doc.getId());

        InvSerialDisposal after = disposalMapper.selectById(doc.getId());
        assertEquals("APPROVED", after.getStatus());
        assertNotNull(after.getAuditTime());
        assertDecimal("0", qtyOf(sn));
    }

    // ---------------------------------------------------------------- 结论可再判 + 复用（例 14~15）

    @Test
    @DisplayName("14 让步接收后再判不合格：再次冻结（结论可再判）")
    void concedeThenFailAgain() {
        String sn = "SN-DP-N";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-114 轻微划伤");
        InvSerialDisposal doc = createDoc("CONCEDE", sn, "让步接收");
        disposalService.approve(doc.getId());
        assertEquals("ACTIVE", serialMapper.selectById(serialId).getStatus());

        serialService.judgeInspection(serialId, "FAILED", "客户使用中再次反馈故障");
        BaseSerial after = serialMapper.selectById(serialId);
        assertEquals("FAILED", after.getInspectionStatus());
        assertEquals("FROZEN", after.getStatus(), "再判不合格要重新冻住");
    }

    @Test
    @DisplayName("15 已报废的号再次入库：档案重置 ACTIVE + NONE、原因清空、可正常出库")
    void scrappedSerialCanReturn() {
        String sn = "SN-DP-O";
        Long serialId = receiveOne(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-115 主板故障");
        InvSerialDisposal doc = scrap(sn);
        disposalService.approve(doc.getId());
        assertEquals("SCRAPPED", serialMapper.selectById(serialId).getStatus());

        // 退货返工后供应商把同一台机器送回来：再入库一次
        receiveOne(sn);
        BaseSerial after = serialMapper.selectById(serialId);
        assertEquals("ACTIVE", after.getStatus(), "再入库 = 新一次生命周期");
        assertEquals("NONE", after.getInspectionStatus(), "结论必须清掉，否则一入库就又被冻住");
        assertNull(after.getStatusReason());
        assertDecimal("1", qtyOf(sn));

        inventoryService.decreaseTx(SERIAL_MAT, WH1, sn, BigDecimal.ONE,
                "SALE_OUT", "SALES_DELIVERY", null, null);
        assertDecimal("0", qtyOf(sn), "重置后能正常出库");
        assertNotNull(doc.getDocNo());
    }

    // ---------------------------------------------------------------- 采购退货放行（例 16）

    @Test
    @DisplayName("16 采购退货出库冻结件：放行成功，库存归零、档案仍 FROZEN")
    void purchaseReturnAllowsFrozen() {
        String sn = "SN-DP-P";
        Fixture f = receiveWithSerial(sn);
        Long serialId = serialId(sn);
        serialService.judgeInspection(serialId, "FAILED", "IQC-116 来料全部不合格");

        ReturnCreateRequest req = new ReturnCreateRequest();
        req.setSupplierId(SUPPLIER);
        req.setWarehouseId(WH1);
        req.setReturnDate(LocalDate.now());
        req.setReturnReason("QUALITY");
        ReturnCreateRequest.Item item = new ReturnCreateRequest.Item();
        item.setReceiveItemId(f.receiveItemId);
        item.setQuantity(BigDecimal.ONE);
        item.setSerialNos(sn);
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReturn ret = purchaseReturnService.create(req);
        purchaseReturnService.approve(ret.getId());

        assertDecimal("0", qtyOf(sn), "退货回供应商是冻结件的正规出口之一，不能拦");
        assertEquals(1, txCount("PUR_RET"));
        assertEquals("FROZEN", serialMapper.selectById(serialId).getStatus(),
                "退货不改档案状态：货走了但结论还是不合格");
    }

    // ---------------------------------------------------------------- 候选清单

    @Test
    @DisplayName("17 候选清单：只出不合格且仍在库的件，已被在途单占用的不出现")
    void failedSerialsList() {
        String ok = "SN-DP-Q1";
        String bad = "SN-DP-Q2";
        String busy = "SN-DP-Q3";
        Long okId = receiveOne(ok);
        Long badId = receiveOne(bad);
        Long busyId = receiveOne(busy);
        serialService.judgeInspection(okId, "PASSED", "合格");
        serialService.judgeInspection(badId, "FAILED", "IQC-117 不合格");
        serialService.judgeInspection(busyId, "FAILED", "IQC-118 不合格");
        InvSerialDisposal running = createDoc("SCRAP", busy, "报废");

        List<SerialDisposalCandidate> list = disposalService.failedSerials(SERIAL_MAT, WH1, null);

        List<String> nos = list.stream().map(SerialDisposalCandidate::getSerialNo).toList();
        assertTrue(nos.contains(bad), nos.toString());
        assertTrue(!nos.contains(ok), "合格件不该出现");
        assertTrue(!nos.contains(busy), "已被 " + running.getDocNo() + " 占用，不该出现");
        assertEquals(WH1, list.get(0).getWarehouseId());
        assertEquals(0, new BigDecimal("1").compareTo(list.get(0).getOnHandQty()));
        assertNotNull(list.get(0).getInspectionNote());
    }

    // ---------------------------------------------------------------- 造数与断言辅助

    private InvSerialDisposal scrap(String sn) {
        return createDoc("SCRAP", sn, "IQC 判定不合格，报废");
    }

    private InvSerialDisposal createDoc(String type, String sn, String reason) {
        return disposalService.create(request(type, sn, reason));
    }

    private SerialDisposalRequest request(String type, String sn, String reason) {
        SerialDisposalRequest req = new SerialDisposalRequest();
        req.setDisposalType(type);
        req.setWarehouseId(WH1);
        req.setReason(reason);
        SerialDisposalRequest.Item item = new SerialDisposalRequest.Item();
        item.setSerialId(serialId(sn));
        req.setItems(new ArrayList<>(List.of(item)));
        return req;
    }

    /** 采购入库 1 件（单价 10）并返回档案 id */
    private Long receiveOne(String sn) {
        receiveWithSerial(sn);
        return serialId(sn);
    }

    private Fixture receiveWithSerial(String sn) {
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
        item.setSerialNos(sn);
        req.setItems(new ArrayList<>(List.of(item)));
        Long receiveId = purchaseReceiveService.create(req).getId();
        purchaseReceiveService.approve(receiveId);

        Long receiveItemId = jdbc.queryForObject(
                "SELECT id FROM purchase_receive_item WHERE receive_id = ? ORDER BY id LIMIT 1",
                Long.class, receiveId);
        return new Fixture(receiveId, receiveItemId);
    }

    private record Fixture(Long receiveId, Long receiveItemId) {
    }

    @Autowired private com.yichen.inventory.mapper.InvSerialDisposalMapper disposalMapper;

    private Long serialId(String serialNo) {
        return jdbc.queryForObject(
                "SELECT id FROM base_serial WHERE material_id = ? AND serial_no = ? AND deleted = FALSE",
                Long.class, SERIAL_MAT, serialNo);
    }

    private BigDecimal qtyOf(String batchNo) {
        List<BigDecimal> list = jdbc.query(
                "SELECT COALESCE(SUM(quantity), 0) FROM inv_stock WHERE material_id = ? AND batch_no = ? AND deleted = FALSE",
                (rs, i) -> rs.getBigDecimal(1), SERIAL_MAT, batchNo);
        return list.isEmpty() || list.get(0) == null ? BigDecimal.ZERO : list.get(0);
    }

    private int txCount(String transType) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND trans_type = ? AND deleted = FALSE",
                Integer.class, SERIAL_MAT, transType);
        return count == null ? 0 : count;
    }

    /** 借/贷科目断言：code → 有符号金额（借正贷负） */
    private void assertLines(long voucherId, Map<String, String> expected) {
        List<Map<String, Object>> lines = jdbc.queryForList(
                "SELECT subject_code, debit_amount, credit_amount FROM fin_voucher_line WHERE voucher_id = ?",
                voucherId);
        assertEquals(expected.size(), lines.size(), "分录条数");
        for (Map<String, Object> line : lines) {
            String code = (String) line.get("subject_code");
            BigDecimal debit = (BigDecimal) line.get("debit_amount");
            BigDecimal credit = (BigDecimal) line.get("credit_amount");
            BigDecimal signed = (debit == null ? BigDecimal.ZERO : debit)
                    .subtract(credit == null ? BigDecimal.ZERO : credit);
            String want = expected.get(code);
            if (want == null) {
                continue;
            }
            assertEquals(0, new BigDecimal(want).compareTo(signed),
                    "科目 " + code + " 期望 " + want + " 实际 " + signed);
        }
    }

    private void assertDecimal(String expected, BigDecimal actual) {
        assertDecimal(expected, actual, "");
    }

    private void assertDecimal(String expected, BigDecimal actual, String message) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                message + "（期望 " + expected + " 实际 " + actual + "）");
    }

    private void seedBaseData() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            BaseSupplier supplier = new BaseSupplier();
            supplier.setId(SUPPLIER);
            supplier.setCode("DP-SUP");
            supplier.setName("处置测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("DP-CUS");
            customer.setName("处置测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditLimit(new BigDecimal("1000000"));
            customer.setCreditCheck("WARN");
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(SERIAL_MAT) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(SERIAL_MAT);
            material.setCode("DP-MAT");
            material.setName("处置测试整机");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setTracking("SERIAL");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WH1) == null) {
            BaseWarehouse wh1 = new BaseWarehouse();
            wh1.setId(WH1);
            wh1.setCode("DP-WH1");
            wh1.setName("处置测试仓");
            wh1.setStatus("ENABLED");
            wh1.setDeleted(false);
            warehouseMapper.insert(wh1);
        }
        if (warehouseMapper.selectById(WH2) == null) {
            BaseWarehouse wh2 = new BaseWarehouse();
            wh2.setId(WH2);
            wh2.setCode("DP-WH2");
            wh2.setName("处置测试二仓");
            wh2.setStatus("ENABLED");
            wh2.setDeleted(false);
            warehouseMapper.insert(wh2);
        }
    }
}
