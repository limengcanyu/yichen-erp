package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.dto.PurchaseOrderRequest;
import com.yichen.purchase.dto.PurchasePriceAgreementRequest;
import com.yichen.purchase.dto.PurchasePriceQuoteView;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchasePriceAgreement;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchasePriceAgreementService;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M136 供应商价格协议（见 docs/supplier-price-agreement-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 取价链 协议 &gt; 物料参考进价 &gt; 无（NONE 时价 0，不阻断开单）；</li>
 *   <li>② 生效区间按<b>单据日期</b>判，未生效/已失效都不命中，端点当天命中；</li>
 *   <li>③ 停用行不参与取价，但仍占唯一键（同起点重建被拒，且文案点出状态）；</li>
 *   <li>④ 同供应商同物料「生效区间相交」→ 拒绝；首尾相接放行；两端都不限的两条必须拒（取价会有两个候选）；</li>
 *   <li>⑤ 单据行留痕：不传价取价落 source，传价落 MANUAL 但保留协议价快照；</li>
 *   <li>⑥ 最近成交只认已过账入库单、倒序、近 90 天加权均价；<b>不参与取价</b>（D7）；</li>
 *   <li>⑦ 改协议价不影响历史单据行金额。</li>
 * </ul>
 */
class PurchasePriceAgreementTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 885301L;
    private static final Long SUPPLIER_B = 885302L;
    /** 参考进价 15 的物料 */
    private static final Long MATERIAL = 885303L;
    /** 参考进价 0 的物料 */
    private static final Long MATERIAL_FREE = 885304L;

    @Autowired private PurchasePriceAgreementService agreementService;
    @Autowired private PurchaseOrderService orderService;
    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null,
                        List.of(new SimpleGrantedAuthority("purchase:price"),
                                new SimpleGrantedAuthority("purchase:order"))));
        seed();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- ① 取价链 ----------------

    @Test
    @DisplayName("协议命中：协议价 12 优先于物料参考进价 15")
    void agreementHit() {
        agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        PurchasePriceQuoteView q = quote(SUPPLIER, MATERIAL, "2027-01-05");
        assertEquals(PurchasePriceQuoteView.AGREEMENT, q.getSource());
        assertEquals(new BigDecimal("12.0000"), q.getPrice());
        assertEquals(new BigDecimal("12.0000"), q.getAgreementPrice());
        assertNotNull(q.getAgreementId());
        assertEquals(new BigDecimal("15.0000"), q.getMaterialPrice());
    }

    @Test
    @DisplayName("换供应商不命中 → 回落物料参考进价 15")
    void otherSupplierFallsBackToMaterial() {
        agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        PurchasePriceQuoteView q = quote(SUPPLIER_B, MATERIAL, "2027-01-05");
        assertEquals(PurchasePriceQuoteView.MATERIAL, q.getSource());
        assertEquals(new BigDecimal("15.0000"), q.getPrice());
    }

    @Test
    @DisplayName("既无协议也无参考进价 → NONE、价 0，开单不报错")
    void noneWhenNothingConfigured() {
        PurchasePriceQuoteView q = quote(SUPPLIER, MATERIAL_FREE, "2027-01-05");
        assertEquals(PurchasePriceQuoteView.NONE, q.getSource());
        assertEquals(0, q.getPrice().compareTo(BigDecimal.ZERO));

        PurchaseOrder order = orderService.create(orderReq(SUPPLIER, MATERIAL_FREE, "2", null));
        assertEquals(PurchasePriceQuoteView.NONE, priceSourceOf(order.getId()));
        assertEquals(0, rowPriceOf(order.getId()).compareTo(BigDecimal.ZERO));
    }

    // ---------------- ② 生效区间 ----------------

    @Test
    @DisplayName("未生效：valid_from=2027-03-01，单据日期 2027-02-28 不命中")
    void beforeValidFromFallsBack() {
        agreement(SUPPLIER, MATERIAL, "12", "2027-03-01", null);
        assertEquals(PurchasePriceQuoteView.MATERIAL, quote(SUPPLIER, MATERIAL, "2027-02-28").getSource());
    }

    @Test
    @DisplayName("已失效：valid_to=2026-12-31，2027-01-05 不命中；截止日当天仍命中（含端点）")
    void expiredFallsBackButEndpointHit() {
        agreement(SUPPLIER, MATERIAL, "12", "2026-01-01", "2026-12-31");
        assertEquals(PurchasePriceQuoteView.MATERIAL, quote(SUPPLIER, MATERIAL, "2027-01-05").getSource());
        assertEquals(new BigDecimal("12.0000"), quote(SUPPLIER, MATERIAL, "2026-12-31").getPrice());
    }

    // ---------------- ③ 停用占键 ----------------

    @Test
    @DisplayName("停用不参与取价，但同起点重建被拒（停用行仍占唯一键，文案点出 DISABLED）")
    void disabledNotMatchedButKeyOccupied() {
        PurchasePriceAgreement a = agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        agreementService.setStatus(a.getId(), PurchasePriceAgreement.DISABLED);

        assertEquals(PurchasePriceQuoteView.MATERIAL, quote(SUPPLIER, MATERIAL, "2027-01-05").getSource());

        BusinessException e = assertThrows(BusinessException.class,
                () -> agreement(SUPPLIER, MATERIAL, "13", "2027-01-01", null));
        assertTrue(e.getMessage().contains("已有一条"), e.getMessage());
        assertTrue(e.getMessage().contains("DISABLED"), "文案要点出冲突行状态: " + e.getMessage());
    }

    // ---------------- ④ 冲突校验 ----------------

    @Test
    @DisplayName("生效区间相交 → 拒绝（文案含冲突区间）")
    void overlapRejected() {
        agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        BusinessException e = assertThrows(BusinessException.class,
                () -> agreement(SUPPLIER, MATERIAL, "13", "2027-06-01", "2027-12-31"));
        assertTrue(e.getMessage().contains("2027-01-01"), e.getMessage());
        assertTrue(e.getMessage().contains("重叠"), e.getMessage());
    }

    @Test
    @DisplayName("首尾相接不算相交：2026 年 12 → 2027 年 13 可共存，各按单据日期取价")
    void adjacentPeriodAllowed() {
        agreement(SUPPLIER, MATERIAL, "12", "2026-01-01", "2026-12-31");
        agreement(SUPPLIER, MATERIAL, "13", "2027-01-01", null);
        assertEquals(new BigDecimal("12.0000"), quote(SUPPLIER, MATERIAL, "2026-12-31").getPrice());
        assertEquals(new BigDecimal("13.0000"), quote(SUPPLIER, MATERIAL, "2027-01-01").getPrice());
    }

    @Test
    @DisplayName("两端都不限的两条 → 第二条必须拒（否则取价有两个候选，静默二选一）")
    void bothUnboundedRejected() {
        agreement(SUPPLIER, MATERIAL, "12", null, null);
        BusinessException e = assertThrows(BusinessException.class,
                () -> agreement(SUPPLIER, MATERIAL, "13", null, null));
        assertTrue(e.getMessage().contains("不限 ~ 不限"), e.getMessage());
    }

    // ---------------- ⑤ 单据行留痕 ----------------

    @Test
    @DisplayName("订单行不传价 → 落协议价 12、price_source=AGREEMENT、agreement_id 有值")
    void orderWithoutPriceUsesAgreement() {
        agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        PurchaseOrder order = orderService.create(orderReq(SUPPLIER, MATERIAL, "5", null));

        assertEquals(new BigDecimal("12.0000"), rowPriceOf(order.getId()));
        assertEquals(PurchasePriceQuoteView.AGREEMENT, priceSourceOf(order.getId()));
        assertNotNull(agreementIdOf(order.getId()));
        assertEquals(0, new BigDecimal("60.0000").compareTo(order.getTotalAmount()), "合计按取到的协议价算");
    }

    @Test
    @DisplayName("订单行手填 20 → 保存成功、price_source=MANUAL、协议价快照 12 留着")
    void orderManualPriceKeepsSnapshot() {
        agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        PurchaseOrder order = orderService.create(orderReq(SUPPLIER, MATERIAL, "5", "20"));

        assertEquals(new BigDecimal("20.0000"), rowPriceOf(order.getId()));
        assertEquals(PurchasePriceQuoteView.MANUAL, priceSourceOf(order.getId()));
        assertEquals(0, new BigDecimal("12.0000").compareTo(jdbc.queryForObject(
                "SELECT agreement_price FROM purchase_order_item WHERE order_id = ?",
                BigDecimal.class, order.getId())), "手工议价也要留协议价快照，供事后追溯");
    }

    // ---------------- ⑥ 最近成交（只提示） ----------------

    @Test
    @DisplayName("最近成交：两笔已过账入库倒序返回，近 90 天加权均价 = 加权值")
    void recentDealsFromApprovedReceives() {
        receive(886201L, "APPROVED", "2026-12-20", "15", "10");
        receive(886202L, "APPROVED", "2026-12-28", "18", "20");

        PurchasePriceQuoteView q = quote(SUPPLIER, MATERIAL, "2027-01-05");
        assertEquals(2, q.getLastDeals().size());
        assertEquals(LocalDate.parse("2026-12-28"), q.getLastDeals().get(0).getDate(), "最新的在前");
        assertEquals(new BigDecimal("18.0000"), q.getLastDeals().get(0).getPrice());
        assertNotNull(q.getLastDeals().get(0).getSupplierName(), "供应商名称要回填（坑 58）");
        // (15×10 + 18×20) / 30 = 17
        assertEquals(0, new BigDecimal("17.0000").compareTo(q.getAvg90d()), "加权均价: " + q.getAvg90d());
        // D7：最近成交不参与取价——没有协议时仍取物料参考进价 15，而不是最近一笔 18
        assertEquals(PurchasePriceQuoteView.MATERIAL, q.getSource());
        assertEquals(new BigDecimal("15.0000"), q.getPrice());
    }

    @Test
    @DisplayName("最近成交忽略草稿入库单（还没真正入库，价不具参考性）")
    void draftReceiveIgnored() {
        receive(886203L, "APPROVED", "2026-12-20", "15", "10");
        receive(886204L, "DRAFT", "2026-12-29", "99", "10");

        PurchasePriceQuoteView q = quote(SUPPLIER, MATERIAL, "2027-01-05");
        assertEquals(1, q.getLastDeals().size());
        assertEquals(new BigDecimal("15.0000"), q.getLastDeals().get(0).getPrice());
        assertEquals(0, new BigDecimal("15.0000").compareTo(q.getAvg90d()), "草案价不能进均价");
    }

    // ---------------- ⑦ 历史不受影响 ----------------

    @Test
    @DisplayName("改协议价不影响历史单据行（金额早已物化）")
    void priceChangeDoesNotTouchHistory() {
        PurchasePriceAgreement a = agreement(SUPPLIER, MATERIAL, "12", "2027-01-01", null);
        PurchaseOrder order = orderService.create(orderReq(SUPPLIER, MATERIAL, "5", null));
        assertEquals(new BigDecimal("12.0000"), rowPriceOf(order.getId()));

        PurchasePriceAgreementRequest change = new PurchasePriceAgreementRequest();
        change.setSupplierId(SUPPLIER);
        change.setMaterialId(MATERIAL);
        change.setPrice(new BigDecimal("14"));
        change.setValidFrom(LocalDate.parse("2027-01-01"));
        agreementService.update(a.getId(), change);

        assertEquals(new BigDecimal("12.0000"), rowPriceOf(order.getId()), "历史行金额不变");
        assertEquals(new BigDecimal("14.0000"), quote(SUPPLIER, MATERIAL, "2027-01-05").getPrice());
    }

    // ---------------- 造数与读取 ----------------

    private void seed() {
        if (supplierMapper.selectById(SUPPLIER) == null) {
            supplier(SUPPLIER, "PA-S1", "协议供应商一");
        }
        if (supplierMapper.selectById(SUPPLIER_B) == null) {
            supplier(SUPPLIER_B, "PA-S2", "协议供应商二");
        }
        if (materialMapper.selectById(MATERIAL) == null) {
            material(MATERIAL, "PA-M1", "协议物料一", "15");
        }
        if (materialMapper.selectById(MATERIAL_FREE) == null) {
            material(MATERIAL_FREE, "PA-M2", "协议物料无价", "0");
        }
    }

    private void supplier(Long id, String code, String name) {
        BaseSupplier s = new BaseSupplier();
        s.setId(id);
        s.setCode(code);
        s.setName(name);
        s.setStatus("ENABLED");
        s.setDeleted(false);
        supplierMapper.insert(s);
    }

    private void material(Long id, String code, String name, String purchasePrice) {
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setStatus("ENABLED");
        m.setDeleted(false);
        m.setPurchasePrice(new BigDecimal(purchasePrice));
        m.setSafetyStock(BigDecimal.ZERO);
        m.setMinOrderQty(BigDecimal.ZERO);
        m.setOrderMultiple(BigDecimal.ZERO);
        m.setMinProductionQty(BigDecimal.ZERO);
        m.setProductionRounding(BigDecimal.ZERO);
        materialMapper.insert(m);
    }

    /** 直插一张入库单（头 + 一行）：最近成交只读这两张表，不必走完整过账链路 */
    private void receive(Long id, String status, String receiveDate, String price, String quantity) {
        jdbc.update("INSERT INTO purchase_receive (id, tenant_id, order_id, supplier_id, warehouse_id, "
                        + "receive_date, total_qty, status, deleted, created_time) "
                        + "VALUES (?, 1, 886200, ?, 1, ?, ?, ?, FALSE, NOW())",
                id, SUPPLIER, LocalDate.parse(receiveDate), new BigDecimal(quantity), status);
        jdbc.update("INSERT INTO purchase_receive_item (id, tenant_id, receive_id, order_item_id, material_id, "
                        + "quantity, price, amount, status, deleted, created_time) "
                        + "VALUES (?, 1, ?, 886200, ?, ?, ?, ?, 'ENABLED', FALSE, NOW())",
                id + 1000, id, MATERIAL, new BigDecimal(quantity), new BigDecimal(price),
                new BigDecimal(price).multiply(new BigDecimal(quantity)));
    }

    private PurchasePriceAgreement agreement(Long supplierId, Long materialId, String price,
                                             String validFrom, String validTo) {
        PurchasePriceAgreementRequest req = new PurchasePriceAgreementRequest();
        req.setSupplierId(supplierId);
        req.setMaterialId(materialId);
        req.setPrice(new BigDecimal(price));
        req.setValidFrom(validFrom == null ? null : LocalDate.parse(validFrom));
        req.setValidTo(validTo == null ? null : LocalDate.parse(validTo));
        return agreementService.create(req);
    }

    private PurchasePriceQuoteView quote(Long supplierId, Long materialId, String date) {
        return agreementService.quote(supplierId, materialId, LocalDate.parse(date));
    }

    private PurchaseOrderRequest orderReq(Long supplierId, Long materialId, String qty, String price) {
        PurchaseOrderRequest req = new PurchaseOrderRequest();
        req.setSupplierId(supplierId);
        req.setOrderDate(LocalDate.parse("2027-01-05"));
        PurchaseOrderRequest.Item item = new PurchaseOrderRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(price == null ? null : new BigDecimal(price));
        req.setItems(List.of(item));
        return req;
    }

    private BigDecimal rowPriceOf(Long orderId) {
        return jdbc.queryForObject("SELECT price FROM purchase_order_item WHERE order_id = ?",
                BigDecimal.class, orderId);
    }

    private String priceSourceOf(Long orderId) {
        return jdbc.queryForObject("SELECT price_source FROM purchase_order_item WHERE order_id = ?",
                String.class, orderId);
    }

    private Long agreementIdOf(Long orderId) {
        return jdbc.queryForObject("SELECT agreement_id FROM purchase_order_item WHERE order_id = ?",
                Long.class, orderId);
    }
}
