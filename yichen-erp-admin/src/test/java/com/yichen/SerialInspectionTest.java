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
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.ReceiveRequest;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseReceiveService;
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
 * 检验结论判定联动冻结（M69，{@code docs/serial-inspection-design.md}）。
 *
 * <p>锁的是三条语义：<b>FAILED 自动冻结</b>（复用 M68 的 30006，不另造一套）、
 * <b>PASSED 不自动解冻</b>（否则改判就是绕过冻结的路）、<b>PENDING 不拦出库</b>
 * （没有质检库存类别，拦了等于入库即停摆）。</p>
 */
class SerialInspectionTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 882101L;
    private static final Long CUSTOMER = 882102L;
    private static final Long WH1 = 882103L;
    private static final Long SERIAL_MAT = 882104L;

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

    // ---------------------------------------------------------------- 判定本身（例 1~3）

    @Test
    @DisplayName("1 判不合格（带说明）：结论三列落库，状态自动冻结，原因带前缀")
    void failedFreezesWithReason() {
        Long id = receiveOne("SN-IQ-A");
        BaseSerial result = serialService.judgeInspection(id, "FAILED", "来料检验 IQC-001 外观划伤");

        assertEquals("FAILED", result.getInspectionStatus());
        assertEquals("来料检验 IQC-001 外观划伤", result.getInspectionNote());
        assertNotNull(result.getInspectionAt(), "判定时间必须落库，页面要显示什么时候判的");
        assertEquals("FROZEN", result.getStatus());
        assertTrue(result.getStatusReason().startsWith("检验不合格："), result.getStatusReason());
        assertTrue(result.getStatusReason().contains("外观划伤"), result.getStatusReason());
        assertNotNull(result.getStatusChangedAt());
    }

    @Test
    @DisplayName("2 判不合格不写说明：10001，结论与状态都不变（不能半判）")
    void failedRequiresNote() {
        Long id = receiveOne("SN-IQ-B");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> serialService.judgeInspection(id, "FAILED", "   "));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("必须写清原因"), ex.getMessage());

        BaseSerial after = serialMapper.selectById(id);
        assertEquals("NONE", after.getInspectionStatus(), "被拒后不能留下半个结论");
        assertEquals("ACTIVE", after.getStatus(), "被拒后不能冻结");
    }

    @Test
    @DisplayName("3 非法结论：10001")
    void illegalVerdictRejected() {
        Long id = receiveOne("SN-IQ-C");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> serialService.judgeInspection(id, "OK", null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("NONE / PENDING / PASSED / FAILED"), ex.getMessage());
    }

    // ---------------------------------------------------------------- 与出库的联动（例 4~6）

    @Test
    @DisplayName("4 判不合格后出库：30006，消息含「检验不合格」与说明原文，库存与流水未变")
    void failedBlocksDelivery() {
        Long id = receiveOne("SN-IQ-D");
        serialService.judgeInspection(id, "FAILED", "IQC-002 螺纹不良，整批退回");
        int before = txCount();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> deliver(SERIAL_MAT, "SN-IQ-D", "30"));
        assertEquals(ErrorCode.SERIAL_FROZEN.getCode(), ex.getCode(),
                "不合格件的拦截复用 M68 的冻结码，不另造错误码");
        assertTrue(ex.getMessage().contains("检验不合格"), ex.getMessage());
        assertTrue(ex.getMessage().contains("螺纹不良"), "报错必须带检验说明，仓管据此判断是质量问题：" + ex.getMessage());
        assertDecimal("1", qtyOf("SN-IQ-D"));
        assertEquals(before, txCount());
    }

    @Test
    @DisplayName("5 判合格不改状态：原本可用的仍可用，原本冻结的仍冻结（不自动解冻）")
    void passedNeverUnfreezes() {
        Long id = receiveOne("SN-IQ-E");
        serialService.judgeInspection(id, "PASSED", "IQC-003 全项合格");
        assertEquals("PASSED", serialMapper.selectById(id).getInspectionStatus());
        assertEquals("ACTIVE", serialMapper.selectById(id).getStatus());

        // 先冻结再判合格：不能因为「判合格」就自动放行
        serialService.changeStatus(id, "FROZEN", "客户投诉待判定");
        serialService.judgeInspection(id, "PASSED", "复检合格");
        BaseSerial after = serialMapper.selectById(id);
        assertEquals("PASSED", after.getInspectionStatus());
        assertEquals("FROZEN", after.getStatus(), "判合格不是放行动作，冻结必须由人解");
    }

    @Test
    @DisplayName("6 判待检不拦出库：出库成功，结论保持 PENDING")
    void pendingDoesNotBlock() {
        Long id = receiveOne("SN-IQ-F");
        serialService.judgeInspection(id, "PENDING", "送质量部待检");
        assertEquals("PENDING", serialMapper.selectById(id).getInspectionStatus());

        deliver(SERIAL_MAT, "SN-IQ-F", "30");
        assertDecimal("0", qtyOf("SN-IQ-F"), "待检不拦出库（没有质检库存类别，拦了等于入库即停摆）");
        assertEquals("PENDING", serialMapper.selectById(id).getInspectionStatus());
    }

    // ---------------------------------------------------------------- 封堵绕过（例 7~8）

    @Test
    @DisplayName("7 通用 PUT 改结论无效：传 PASSED 后库里仍是 FAILED、仍冻结")
    void genericUpdateCannotChangeVerdict() {
        Long id = receiveOne("SN-IQ-G");
        serialService.judgeInspection(id, "FAILED", "IQC-004 划伤");

        BaseSerial form = new BaseSerial();
        form.setInspectionStatus("PASSED");
        form.setInspectionNote("想绕过判定");
        form.setRemark("改备注");
        serialService.update(id, form);

        BaseSerial after = serialMapper.selectById(id);
        assertEquals("FAILED", after.getInspectionStatus(), "结论只能走判定接口，else 等于留了「改字段当通过检验」的后门");
        assertEquals("IQC-004 划伤", after.getInspectionNote(), "说明也不能被通用编辑改掉");
        assertEquals("FROZEN", after.getStatus());
        assertEquals("改备注", after.getRemark(), "普通字段照常可改，别把整条更新废了");
    }

    @Test
    @DisplayName("8 手工建档带结论被忽略：库中为 NONE 且未冻结")
    void createIgnoresVerdict() {
        BaseSerial form = new BaseSerial();
        form.setMaterialId(SERIAL_MAT);
        form.setSerialNo("SN-IQ-H");
        form.setInspectionStatus("FAILED");
        form.setInspectionNote("建档时就想判不合格");
        BaseSerial created = serialService.create(form);

        assertEquals("NONE", created.getInspectionStatus(), "建档一律 NONE：带了结论就会绕过自动冻结");
        assertNull(created.getInspectionNote());
        assertEquals("ACTIVE", created.getStatus());
    }

    // ---------------------------------------------------------------- 解冻门槛（例 9~10）

    @Test
    @DisplayName("9 不合格件解冻不填原因：10001（放行不合格品必须留依据）")
    void unfreezeFailedRequiresReason() {
        Long id = receiveOne("SN-IQ-I");
        serialService.judgeInspection(id, "FAILED", "IQC-005 尺寸超差");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> serialService.changeStatus(id, "ACTIVE", null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("放行必须填写原因"), ex.getMessage());
        assertEquals("FROZEN", serialMapper.selectById(id).getStatus());
    }

    @Test
    @DisplayName("10 不合格件解冻填原因：可放行，但结论仍是 FAILED（结论是历史事实）")
    void unfreezeFailedWithReason() {
        Long id = receiveOne("SN-IQ-J");
        serialService.judgeInspection(id, "FAILED", "IQC-006 外观不良");
        BaseSerial result = serialService.changeStatus(id, "ACTIVE", "让步接收：技术部特批 2026-12-24");

        assertEquals("ACTIVE", result.getStatus());
        assertEquals("FAILED", result.getInspectionStatus(), "放行不等于翻案，结论要留着");
        assertEquals("让步接收：技术部特批 2026-12-24", result.getStatusReason());

        deliver(SERIAL_MAT, "SN-IQ-J", "30");
        assertDecimal("0", qtyOf("SN-IQ-J"), "解冻后能正常出库");
    }

    // ---------------------------------------------------------------- 与人工冻结共存（例 11）

    @Test
    @DisplayName("11 人工冻结后再判不合格：不覆盖人工原因，但检验说明照写")
    void failedKeepsManualReason() {
        Long id = receiveOne("SN-IQ-K");
        serialService.changeStatus(id, "FROZEN", "客户投诉异响，待质量判定");
        BaseSerial before = serialMapper.selectById(id);

        serialService.judgeInspection(id, "FAILED", "IQC-007 轴承异响复现");
        BaseSerial after = serialMapper.selectById(id);
        assertEquals("客户投诉异响，待质量判定", after.getStatusReason(), "人工冻结原因正在处理中，不能被盖掉线索");
        assertEquals("FAILED", after.getInspectionStatus());
        assertEquals("IQC-007 轴承异响复现", after.getInspectionNote());
        assertEquals(before.getStatusChangedAt(), after.getStatusChangedAt(), "状态没变化，冻结时间不能被刷新");
    }

    // ---------------------------------------------------------------- 撤销与改判（例 12~14）

    @Test
    @DisplayName("12 判 NONE 撤销结论：结论清空且不清掉已解冻的状态")
    void noneRevokesVerdict() {
        Long id = receiveOne("SN-IQ-L");
        serialService.judgeInspection(id, "FAILED", "IQC-008 划伤");
        serialService.changeStatus(id, "ACTIVE", "返修后放行");

        BaseSerial result = serialService.judgeInspection(id, "NONE", null);
        assertEquals("NONE", result.getInspectionStatus());
        assertNull(result.getInspectionNote(), "撤销结论要把说明一起清掉，留着会让人以为还判过不合格");
        assertEquals("ACTIVE", result.getStatus(), "撤销结论不反向操作状态");
    }

    @Test
    @DisplayName("13 已售出的件判不合格：允许判定并冻结（判定是档案属性，不看库存位置）")
    void failedAfterDelivery() {
        Long id = receiveOne("SN-IQ-M");
        deliver(SERIAL_MAT, "SN-IQ-M", "30");
        assertDecimal("0", qtyOf("SN-IQ-M"));

        BaseSerial result = serialService.judgeInspection(id, "FAILED", "客户反馈批量故障，追溯判定");
        assertEquals("FROZEN", result.getStatus(), "已售出的件也要冻住，否则退回入库后会被再次发出");
        assertEquals("FAILED", result.getInspectionStatus());
    }

    @Test
    @DisplayName("14 改判 PASSED → FAILED：允许，说明覆盖为新内容并冻结")
    void verdictCanBeRevised() {
        Long id = receiveOne("SN-IQ-N");
        serialService.judgeInspection(id, "PASSED", "IQC-009 抽检合格");
        assertEquals("ACTIVE", serialMapper.selectById(id).getStatus());

        BaseSerial result = serialService.judgeInspection(id, "FAILED", "同批另一只发现裂纹，整批改判");
        assertEquals("FAILED", result.getInspectionStatus());
        assertEquals("同批另一只发现裂纹，整批改判", result.getInspectionNote(), "改判要覆盖成新说明，留着旧的会误导");
        assertEquals("FROZEN", result.getStatus());
    }

    // ---------------------------------------------------------------- 造数与断言辅助

    /** 采购入库 1 件并返回该件档案 id */
    private Long receiveOne(String serialNo) {
        receive(SERIAL_MAT, "1", serialNo);
        return serialId(serialNo);
    }

    private PurchaseReceive receive(Long materialId, String qty, String serialNos) {
        PurchaseOrderRequest orderReq = new PurchaseOrderRequest();
        orderReq.setSupplierId(SUPPLIER);
        orderReq.setOrderDate(LocalDate.now());
        PurchaseOrderRequest.Item orderItem = new PurchaseOrderRequest.Item();
        orderItem.setMaterialId(materialId);
        orderItem.setQuantity(new BigDecimal(qty));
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
        item.setQuantity(new BigDecimal(qty));
        item.setSerialNos(serialNos);
        req.setItems(new ArrayList<>(List.of(item)));
        PurchaseReceive receive = purchaseReceiveService.create(req);
        purchaseReceiveService.approve(receive.getId());
        return receive;
    }

    private void deliver(Long materialId, String serialNos, String price) {
        SalesOrderRequest orderReq = new SalesOrderRequest();
        orderReq.setCustomerId(CUSTOMER);
        orderReq.setOrderDate(LocalDate.now());
        SalesOrderRequest.Item orderItem = new SalesOrderRequest.Item();
        orderItem.setMaterialId(materialId);
        orderItem.setQuantity(BigDecimal.ONE);
        orderItem.setPrice(new BigDecimal(price));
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
        item.setSerialNos(serialNos);
        req.setItems(new ArrayList<>(List.of(item)));
        SalesDelivery delivery = salesDeliveryService.create(req);
        salesDeliveryService.approve(delivery.getId());
    }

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

    private int txCount() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inv_transaction WHERE material_id = ? AND deleted = FALSE",
                Integer.class, SERIAL_MAT);
        return count == null ? 0 : count;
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
            supplier.setCode("IQ-SUP");
            supplier.setName("检验测试供应商");
            supplier.setStatus("ENABLED");
            supplier.setDeleted(false);
            supplierMapper.insert(supplier);
        }
        if (customerMapper.selectById(CUSTOMER) == null) {
            BaseCustomer customer = new BaseCustomer();
            customer.setId(CUSTOMER);
            customer.setCode("IQ-CUS");
            customer.setName("检验测试客户");
            customer.setStatus("ENABLED");
            customer.setDeleted(false);
            customer.setCreditLimit(new BigDecimal("1000000"));
            customer.setCreditCheck("WARN");
            customerMapper.insert(customer);
        }
        if (materialMapper.selectById(SERIAL_MAT) == null) {
            BaseMaterial material = new BaseMaterial();
            material.setId(SERIAL_MAT);
            material.setCode("IQ-MAT");
            material.setName("检验测试整机");
            material.setUnit("PCS");
            material.setStatus("ENABLED");
            material.setTracking("SERIAL");
            material.setDeleted(false);
            materialMapper.insert(material);
        }
        if (warehouseMapper.selectById(WH1) == null) {
            BaseWarehouse warehouse = new BaseWarehouse();
            warehouse.setId(WH1);
            warehouse.setCode("IQ-WH1");
            warehouse.setName("检验测试仓");
            warehouse.setStatus("ENABLED");
            warehouse.setDeleted(false);
            warehouseMapper.insert(warehouse);
        }
    }
}
