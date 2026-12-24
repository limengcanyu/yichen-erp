package com.yichen;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.openapi.dto.PurchaseInTransitView;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.purchase.dto.PurchaseQuotationRequest;
import com.yichen.purchase.dto.PurchaseQuotationResponse;
import com.yichen.purchase.dto.QuotationCompareRow;
import com.yichen.purchase.dto.QuotationConvertRequest;
import com.yichen.purchase.dto.QuotationConvertResponse;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseQuotation;
import com.yichen.purchase.entity.PurchaseQuotationItem;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.purchase.service.PurchaseQuotationService;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M49 采购报价单（见 docs/purchase-quotation-design.md）。
 *
 * <p>被锁死的口径：
 * <ul>
 *   <li>① 金额「先折单价、再乘数量」，报价单金额 ≡ 转单后订单金额；</li>
 *   <li>② 明细去重是<b>物料 + 交期</b>（与采购订单同口径）——这是与 M48 刻意相反的一处；</li>
 *   <li>③ 报价单绝不进在途（在途 = 已审核 PO 未收 + 未转单 PR），不碰库存/应付/凭证；</li>
 *   <li>④ 过期（valid_until &lt; today）不允许提交、不允许转单；NULL 永不判过期；当天仍有效；</li>
 *   <li>⑤ 转单生成 <b>DRAFT</b> 订单，明细与账期全继承，行交期留空不伪造（交给 PO 按提前期推算）；</li>
 *   <li>⑥ 转单只一次，CONVERTED 是终态；</li>
 *   <li>⑦ 比价只看有效报价（默认仅 APPROVED），终态永不参与。</li>
 * </ul>
 */
class PurchaseQuotationTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 885501L;
    private static final Long SUPPLIER_B = 885502L;
    private static final Long MATERIAL = 885504L;
    private static final Long MATERIAL_B = 885505L;

    @Autowired private PurchaseQuotationService quotationService;
    @Autowired private PurchaseOrderService orderService;
    @Autowired private OpenApiQueryService openApiQueryService;

    @Autowired private BaseSupplierMapper supplierMapper;
    @Autowired private BaseMaterialMapper materialMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        as();
        seedBaseData();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ---------------- 建单与金额 ----------------

    @Test
    @DisplayName("新建报价：PQ 前缀、DRAFT、合计 = 各行金额之和（口径①）")
    void createQuotation() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "0", null), line(MATERIAL_B, "2", "5", "0", null)));

        assertTrue(q.getDocNo().startsWith("PQ"), q.getDocNo());
        assertEquals("DRAFT", q.getStatus());
        assertDecimal("40", q.getTotalAmount(), "3×10 + 2×5 = 40");

        List<PurchaseQuotationItem> items = items(q.getId());
        assertEquals(2, items.size());
        assertDecimal("10", items.get(0).getUnitPrice(), "无折扣时折后单价 = 原价");
        assertNull(items.get(0).getDeliveryDate(), "行交期留空不兜底（与销售侧相反，设计 §5-④）");
    }

    @Test
    @DisplayName("金额算法：price 10 / 折扣 33.33% / qty 3 → unitPrice 6.6670、amount 20.0010（口径①）")
    void discountAmountAlgorithm() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "33.33", null)));

        PurchaseQuotationItem item = items(q.getId()).get(0);
        assertDecimal("6.667", item.getUnitPrice(), "10 × (100-33.33) / 100 = 6.6670");
        assertDecimal("20.001", item.getAmount(), "6.6670 × 3 = 20.0010");
        assertDecimal("20.001", q.getTotalAmount(), "合计取明细金额");
    }

    @Test
    @DisplayName("折扣两端：0% 不缩水；100% 允许 0 金额行（免费样品）")
    void discountBoundaries() {
        PurchaseQuotation zero = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "2", "10", "0", null)));
        assertDecimal("20", zero.getTotalAmount());

        PurchaseQuotation full = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "2", "10", "100", null)));
        assertDecimal("0", full.getTotalAmount(), "100% 折扣 = 0 金额行，允许保存与转单");

        PurchaseQuotationRequest bad = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "-1", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(bad), "折扣率");

        PurchaseQuotationRequest bad2 = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "101", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(bad2), "折扣率");
    }

    // ---------------- 去重键（口径②，与 M48 相反） ----------------

    @Test
    @DisplayName("同物料不同交期：允许（采购分批到货是常态，与销售侧的物料级去重刻意相反）")
    void sameMaterialDifferentDeliveryAllowed() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "0", "2026-12-30"),
                line(MATERIAL, "5", "9", "0", "2027-01-10")));
        assertEquals(2, items(q.getId()).size(), "同物料两个交期必须能录进来");

        // 转单不能被采购订单的校验拒（核心：源单键必须是目标单键的超集）
        approve(q.getId());
        QuotationConvertResponse resp = quotationService.convert(q.getId(), new QuotationConvertRequest());
        PurchaseOrder order = orderService.detail(resp.getOrderId()).getOrder();
        assertDecimal("75", order.getTotalAmount(), "3×10 + 5×9 = 75");
        assertEquals(2, orderService.detail(order.getId()).getItems().size());
    }

    @Test
    @DisplayName("同物料同交期（含都为空）：被拒")
    void sameMaterialSameDeliveryRejected() {
        PurchaseQuotationRequest dup = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", "2026-12-30"),
                line(MATERIAL, "2", "10", "0", "2026-12-30"));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(dup), "同一物料同一交期");

        PurchaseQuotationRequest dupNull = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null),
                line(MATERIAL, "2", "10", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(dupNull), "同一物料同一交期");
    }

    // ---------------- 编辑与状态守卫 ----------------

    @Test
    @DisplayName("改单只放开 DRAFT/REJECTED、删除只放开 DRAFT")
    void editAndDeleteGuards() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));

        // 草稿可改
        PurchaseQuotationRequest edit = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "2", "10", "0", null));
        quotationService.update(q.getId(), edit);
        assertDecimal("20", totalOf(q.getId()));

        // 提交后不可改、不可删
        quotationService.submit(q.getId());
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.update(q.getId(), edit), "只有草稿/被驳回");
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.delete(q.getId()), "只有草稿");

        // 草稿可删
        PurchaseQuotation draft = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL_B, "1", "10", "0", null)));
        quotationService.delete(draft.getId());
        assertError(ErrorCode.NOT_FOUND, () -> quotationService.detail(draft.getId()), "采购报价单不存在");
    }

    @Test
    @DisplayName("可空字段清空：valid_until / payment_days / 来源请购 / remark 从有值改成 NULL 必须生效（坑 16）")
    void nullableFieldsCleared() {
        PurchaseQuotationRequest req = quotationReq(SUPPLIER, "2026-12-22", "2027-01-31",
                line(MATERIAL, "1", "10", "0", null));
        req.setPaymentDays(30);
        req.setSourceRequisitionId(990101L);
        req.setSourceRequisitionNo("PR-CLEAR-001");
        req.setRemark("有值备注");
        PurchaseQuotation q = quotation(req);
        assertEquals(LocalDate.of(2027, 1, 31), q.getValidUntil());
        assertEquals(30, q.getPaymentDays());
        assertEquals("PR-CLEAR-001", q.getSourceRequisitionNo());

        PurchaseQuotationRequest cleared = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null));
        cleared.setPaymentDays(null);
        quotationService.update(q.getId(), cleared);

        PurchaseQuotation reloaded = quotationService.detail(q.getId()).getQuotation();
        assertNull(reloaded.getValidUntil(), "有效期必须能被清空（updateById 跳 null，靠显式 set 兜底）");
        assertNull(reloaded.getPaymentDays(), "账期必须能被清空");
        assertNull(reloaded.getSourceRequisitionId(), "来源请购 id 必须能被清掉");
        assertNull(reloaded.getSourceRequisitionNo(), "来源请购号必须能被清掉（它跟 id 是同一事实）");
        assertNull(reloaded.getRemark(), "备注必须能被清空");
    }

    @Test
    @DisplayName("无审批规则：提交后 SUBMITTED，approve 直接落地 APPROVED")
    void approveWithoutRule() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        quotationService.submit(q.getId());
        assertEquals("SUBMITTED", status(q.getId()));

        quotationService.approve(q.getId());
        assertEquals("APPROVED", status(q.getId()));
        assertNotNull(jdbc.queryForObject("SELECT auditor_id FROM pur_quotation WHERE id = ?",
                Long.class, q.getId()), "审批人要落库");
    }

    @Test
    @DisplayName("驳回 → REJECTED；reopen → DRAFT 且清空审核痕迹")
    void rejectClearsAuditTraceOnReopen() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        quotationService.submit(q.getId());
        quotationService.reject(q.getId(), "价格偏高");
        assertEquals("REJECTED", status(q.getId()));
        assertNotNull(jdbc.queryForObject("SELECT auditor_id FROM pur_quotation WHERE id = ?",
                Long.class, q.getId()));

        quotationService.reopen(q.getId());
        assertEquals("DRAFT", status(q.getId()));
        assertNull(jdbc.queryForObject("SELECT auditor_id FROM pur_quotation WHERE id = ?",
                Long.class, q.getId()), "reopen 必须清空审核人");
        assertNull(jdbc.queryForObject("SELECT audit_time FROM pur_quotation WHERE id = ?",
                java.sql.Timestamp.class, q.getId()), "reopen 必须清空审核时间");
    }

    // ---------------- 有效期（口径④） ----------------

    @Test
    @DisplayName("已过期：不允许提交、不允许转单，文案带日期")
    void expiredCannotSubmit() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-01", "2026-12-10",
                line(MATERIAL, "1", "10", "0", null)));
        BusinessException ex = assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.submit(q.getId()), "过期");
        assertTrue(ex.getMessage().contains("2026-12-10"), "文案必须带过期日期：" + ex.getMessage());
        assertEquals("DRAFT", status(q.getId()), "提交失败不得改状态");
    }

    @Test
    @DisplayName("有效期为空：永不判过期，可提交可转单")
    void nullValidityNeverExpires() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2020-01-01", null,
                line(MATERIAL, "1", "10", "0", null)));
        approve(q.getId());
        assertFalse(Boolean.TRUE.equals(quotationService.detail(q.getId()).getQuotation().getExpired()),
                "NULL 有效期不得标过期");
        assertNotNull(quotationService.convert(q.getId(), new QuotationConvertRequest()).getOrderNo());
    }

    @Test
    @DisplayName("有效期 = 今天：仍有效（最后一天可以下单），提交与转单都通过")
    void validUntilTodayStillValid() {
        String today = LocalDate.now().toString();
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, today, today,
                line(MATERIAL, "1", "10", "0", null)));
        approve(q.getId());
        assertFalse(Boolean.TRUE.equals(quotationService.detail(q.getId()).getQuotation().getExpired()));
        assertNotNull(quotationService.convert(q.getId(), new QuotationConvertRequest()).getOrderNo());
    }

    @Test
    @DisplayName("有效期早于报价日期：建单即拒")
    void validUntilBeforeQuotationDateRejected() {
        PurchaseQuotationRequest req = quotationReq(SUPPLIER, "2026-12-22", "2026-12-21",
                line(MATERIAL, "1", "10", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(req), "有效期不能早于报价日期");
    }

    // ---------------- 转单（口径⑤⑥） ----------------

    @Test
    @DisplayName("转单继承：供应商/明细/账期/金额全继承，订单为 DRAFT 且回填来源报价")
    void convertInheritsEverything() {
        PurchaseQuotationRequest req = quotationReq(SUPPLIER, "2026-12-22", "2027-01-31",
                line(MATERIAL, "3", "10", "10", "2026-12-30"),
                line(MATERIAL_B, "2", "5", "0", "2027-01-05"));
        req.setPaymentDays(45);
        PurchaseQuotation q = quotation(req);
        approve(q.getId());

        QuotationConvertResponse resp = quotationService.convert(q.getId(),
                new QuotationConvertRequest());
        PurchaseOrder order = orderService.detail(resp.getOrderId()).getOrder();

        assertEquals("DRAFT", order.getStatus(), "转单只生成草稿，订单自己走审批");
        assertEquals(SUPPLIER, order.getSupplierId());
        assertEquals(45, order.getPaymentDays(), "账期继承");
        assertEquals(q.getId(), order.getSourceQuotationId(), "来源报价 id 必须回填");
        assertEquals(q.getDocNo(), order.getSourceQuotationNo());

        List<PurchaseOrderItem> lines = orderService.detail(order.getId()).getItems();
        assertEquals(2, lines.size());
        assertDecimal("9", lines.get(0).getPrice(), "10 × 0.9 = 9.0000 写进订单行单价");
        assertEquals(LocalDate.of(2026, 12, 30), lines.get(0).getDeliveryDate(), "行交期继承");
        assertEquals(LocalDate.of(2027, 1, 5), lines.get(1).getDeliveryDate());
        assertEquals("CONVERTED", status(q.getId()));
        assertEquals(order.getDocNo(), quotationService.detail(q.getId()).getQuotation().getConvertedOrderNo());
    }

    @Test
    @DisplayName("金额恒等：报价单总额 ≡ 转单后订单总额（含折扣行）")
    void quotationTotalEqualsOrderTotal() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "3", "10", "33.33", null),
                line(MATERIAL_B, "2", "100", "0", null)));
        approve(q.getId());
        QuotationConvertResponse resp = quotationService.convert(q.getId(), new QuotationConvertRequest());

        assertDecimal(totalOf(q.getId()).toPlainString(),
                orderService.detail(resp.getOrderId()).getOrder().getTotalAmount(),
                "两侧总额必须一模一样（unitPrice 原样带入，同一乘法）");
        assertDecimal("220.001", orderService.detail(resp.getOrderId()).getOrder().getTotalAmount());
    }

    @Test
    @DisplayName("行交期留空：转单不伪造日期，交给 PO 的 resolveDeliveryDate 推算")
    void convertKeepsNullDeliveryForPoToResolve() {
        // 不设物料提前期 → PO 侧仍为空
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        approve(q.getId());
        QuotationConvertResponse resp = quotationService.convert(q.getId(), new QuotationConvertRequest());
        assertNull(orderService.detail(resp.getOrderId()).getItems().get(0).getDeliveryDate(),
                "物料无提前期时，订单行交期应仍为空（不造日期）");
    }

    @Test
    @DisplayName("转单只一次：第二次报 30002 且文案含首次订单号")
    void convertOnlyOnce() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        approve(q.getId());
        QuotationConvertResponse first = quotationService.convert(q.getId(), new QuotationConvertRequest());

        BusinessException ex = assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.convert(q.getId(), new QuotationConvertRequest()), "不能重复转单");
        assertTrue(ex.getMessage().contains(first.getOrderNo()),
                "文案必须带上首单号：" + ex.getMessage());
    }

    @Test
    @DisplayName("转单守卫：DRAFT / SUBMITTED / 过期 APPROVED 都不许转")
    void convertGuards() {
        PurchaseQuotation draft = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.convert(draft.getId(), new QuotationConvertRequest()), "只有已批准");

        quotationService.submit(draft.getId());
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.convert(draft.getId(), new QuotationConvertRequest()), "只有已批准");

        // 过期草稿：先批准（批准走的是 SUBMITTED 守卫，不校验有效期），再用过期日期拦住转单
        PurchaseQuotation expired = quotation(quotationReq(SUPPLIER, "2026-12-01", "2026-12-10",
                line(MATERIAL_B, "1", "10", "0", null)));
        jdbc.update("UPDATE pur_quotation SET status = 'APPROVED' WHERE id = ?", expired.getId());
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.convert(expired.getId(), new QuotationConvertRequest()), "过期");
    }

    @Test
    @DisplayName("终态：CONVERTED / CLOSED 下所有动作都被拒")
    void terminalStates() {
        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        approve(q.getId());
        quotationService.convert(q.getId(), new QuotationConvertRequest());

        assertError(ErrorCode.INVALID_DOC_STATUS, () -> quotationService.close(q.getId()), "已转为采购订单");
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.update(q.getId(), quotationReq(SUPPLIER, "2026-12-22", null,
                        line(MATERIAL, "1", "10", "0", null))), "只有草稿/被驳回");

        PurchaseQuotation closed = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL_B, "1", "10", "0", null)));
        approve(closed.getId());
        quotationService.close(closed.getId());
        assertEquals("CLOSED", status(closed.getId()));
        assertError(ErrorCode.INVALID_DOC_STATUS, () -> quotationService.close(closed.getId()), "已关闭");
        assertError(ErrorCode.INVALID_DOC_STATUS,
                () -> quotationService.convert(closed.getId(), new QuotationConvertRequest()), "只有已批准");
        // 草稿不能 close（草稿请直接删除，坑 18 的文案要分开写）
        PurchaseQuotation draft = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        assertError(ErrorCode.INVALID_DOC_STATUS, () -> quotationService.close(draft.getId()),
                "不允许流转到 CLOSED");
    }

    // ---------------- 零副作用（口径③） ----------------

    @Test
    @DisplayName("报价单绝不进在途：已批准报价不影响 in-transit 的两个分量")
    void quotationNotInTransit() {
        List<PurchaseInTransitView> before = openApiQueryService.purchaseInTransit(List.of(MATERIAL));
        BigDecimal poBefore = sumPo(before);
        BigDecimal prBefore = sumPr(before);

        PurchaseQuotation q = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "100", "10", "0", null)));
        approve(q.getId());

        List<PurchaseInTransitView> after = openApiQueryService.purchaseInTransit(List.of(MATERIAL));
        assertDecimal(poBefore.toPlainString(), sumPo(after), "报价单不得计入采购订单在途");
        assertDecimal(prBefore.toPlainString(), sumPr(after), "报价单不得计入请购在途");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM purchase_order WHERE source_quotation_id = ?", Integer.class, q.getId()),
                "未转单前不应有任何采购订单");
    }

    // ---------------- 列表筛选 ----------------

    @Test
    @DisplayName("列表筛选：onlyOpen 排除终态；onlyExpired 只回未结的过期单")
    void pageFilters() {
        PurchaseQuotation open = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null)));
        PurchaseQuotation expired = quotation(quotationReq(SUPPLIER_B, "2026-12-01", "2026-12-10",
                line(MATERIAL_B, "1", "10", "0", null)));
        PurchaseQuotation converted = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "20", "0", null)));
        approve(converted.getId());
        quotationService.convert(converted.getId(), new QuotationConvertRequest());

        var openPage = quotationService.page(1, 50, null, null, true, null, null);
        assertTrue(openPage.getRecords().stream().noneMatch(r -> "CONVERTED".equals(r.getStatus())),
                "onlyOpen 不得含已转单");
        assertTrue(openPage.getRecords().stream().anyMatch(r -> r.getId().equals(open.getId())));

        var expiredPage = quotationService.page(1, 50, null, null, null, true, null);
        assertEquals(1, expiredPage.getRecords().size(), "未结的过期单只有一张");
        assertEquals(expired.getId(), expiredPage.getRecords().get(0).getId());
        // 过期天数按「到期日 → 今天」实时算：写死 12 会让这个用例在 12-23 之后就红（坑 107）
        long expectExpiredDays = java.time.temporal.ChronoUnit.DAYS
                .between(java.time.LocalDate.of(2026, 12, 10), java.time.LocalDate.now());
        assertEquals((int) expectExpiredDays, expiredPage.getRecords().get(0).getExpiredDays(),
                "2026-12-10 到期 → 今天共 " + expectExpiredDays + " 天");

        var bySupplier = quotationService.page(1, 50, null, null, null, null, SUPPLIER_B);
        assertEquals(1, bySupplier.getRecords().size());
        assertEquals("报价供应商二", bySupplier.getRecords().get(0).getSupplierName(), "列表回填供应商名称");
    }

    // ---------------- 比价（口径⑦） ----------------

    @Test
    @DisplayName("比价：只回 APPROVED 且未过期，按折后单价升序；validOnly=false 含草稿但永远不含终态")
    void compareByMaterial() {
        // 供应商 A：折后 9.00（已批准）
        PurchaseQuotation a = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "100", "10", "10", "2026-12-30")));
        approve(a.getId());
        // 供应商 B：折后 8.00（已批准，更便宜）
        PurchaseQuotation b = quotation(quotationReq(SUPPLIER_B, "2026-12-22", null,
                line(MATERIAL, "100", "8", "0", "2027-01-10")));
        approve(b.getId());
        // 供应商 A：草稿 7.00（更便宜但未审批）
        PurchaseQuotation draft = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "100", "7", "0", null)));
        // 供应商 A：已过期（不该出现）
        quotation(quotationReq(SUPPLIER, "2026-12-01", "2026-12-10",
                line(MATERIAL, "100", "5", "0", null)));
        // 供应商 A：已转单（终态，不该出现）
        PurchaseQuotation converted = quotation(quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "100", "6", "0", null)));
        approve(converted.getId());
        quotationService.convert(converted.getId(), new QuotationConvertRequest());

        List<QuotationCompareRow> valid = quotationService.compare(MATERIAL, null, null);
        assertEquals(2, valid.size(), "只有两张已批准且在有效期内");
        assertEquals(b.getId(), valid.get(0).getQuotationId(), "折后 8.00 排第一");
        assertEquals(a.getId(), valid.get(1).getQuotationId(), "折后 9.00 排第二");
        assertDecimal("8", valid.get(0).getUnitPrice());
        assertEquals("报价供应商二", valid.get(0).getSupplierName());
        assertTrue(valid.stream().noneMatch(r -> r.getStatus().equals("DRAFT")
                || r.getStatus().equals("CONVERTED")), "终态与草稿都不得出现在默认比价里");

        List<QuotationCompareRow> all = quotationService.compare(MATERIAL, false, null);
        assertEquals(3, all.size(), "放宽后含草稿，但仍不含过期与终态");
        assertEquals(draft.getId(), all.get(0).getQuotationId(), "折后 7.00 最便宜排第一");

        assertEquals(1, quotationService.compare(MATERIAL, null, 1).size(), "limit 生效");
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.compare(null, null, null), "物料");
    }

    // ---------------- 请求校验 ----------------

    @Test
    @DisplayName("请求校验：供应商/物料/数量/单价的顺序与文案")
    void requestValidation() {
        PurchaseQuotationRequest noSupplier = quotationReq(null, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(noSupplier), "供应商不能为空");

        PurchaseQuotationRequest badSupplier = quotationReq(999999L, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(badSupplier), "供应商不存在");

        PurchaseQuotationRequest noItems = quotationReq(SUPPLIER, "2026-12-22", null);
        noItems.setItems(new ArrayList<>());
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(noItems), "报价明细不能为空");

        PurchaseQuotationRequest badMaterial = quotationReq(SUPPLIER, "2026-12-22", null,
                line(999999L, "1", "10", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(badMaterial), "物料不存在");

        PurchaseQuotationRequest badQty = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "0", "10", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(badQty), "数量必须大于 0");

        PurchaseQuotationRequest badPrice = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "-1", "0", null));
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(badPrice), "单价不能为负数");

        PurchaseQuotationRequest badDays = quotationReq(SUPPLIER, "2026-12-22", null,
                line(MATERIAL, "1", "10", "0", null));
        badDays.setPaymentDays(400);
        assertError(ErrorCode.PARAM_ERROR, () -> quotationService.create(badDays), "账期天数");
    }

    // ---------------- 辅助 ----------------

    private PurchaseQuotationRequest quotationReq(Long supplierId, String quotationDate, String validUntil,
                                                  PurchaseQuotationRequest.Item... lines) {
        PurchaseQuotationRequest req = new PurchaseQuotationRequest();
        req.setSupplierId(supplierId);
        req.setQuotationDate(LocalDate.parse(quotationDate));
        req.setValidUntil(validUntil == null ? null : LocalDate.parse(validUntil));
        req.setItems(new ArrayList<>(List.of(lines)));
        return req;
    }

    private PurchaseQuotationRequest.Item line(Long materialId, String qty, String price, String discount,
                                               String deliveryDate) {
        PurchaseQuotationRequest.Item item = new PurchaseQuotationRequest.Item();
        item.setMaterialId(materialId);
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        item.setDiscountRate(new BigDecimal(discount));
        item.setDeliveryDate(deliveryDate == null ? null : LocalDate.parse(deliveryDate));
        return item;
    }

    private PurchaseQuotation quotation(PurchaseQuotationRequest req) {
        return quotationService.create(req);
    }

    /** 提交 + 审批到 APPROVED（测试库无审批规则，approve 直接落地） */
    private void approve(Long quotationId) {
        quotationService.submit(quotationId);
        quotationService.approve(quotationId);
        assertEquals("APPROVED", status(quotationId), "前置条件：报价必须已批准");
    }

    private void seedBaseData() {
        for (Long id : List.of(SUPPLIER, SUPPLIER_B)) {
            if (supplierMapper.selectById(id) == null) {
                BaseSupplier s = new BaseSupplier();
                s.setId(id);
                s.setCode("PQ-S-" + id);
                s.setName(id.equals(SUPPLIER) ? "报价供应商一" : "报价供应商二");
                s.setStatus("ENABLED");
                s.setCreditDays(30);
                s.setDeleted(false);
                supplierMapper.insert(s);
            }
        }
        for (Long id : List.of(MATERIAL, MATERIAL_B)) {
            if (materialMapper.selectById(id) == null) {
                BaseMaterial m = new BaseMaterial();
                m.setId(id);
                m.setCode("PQ-M-" + id);
                m.setName("报价物料" + id);
                m.setSpec("SPEC");
                m.setUnit("PCS");
                m.setStatus("ENABLED");
                m.setDeleted(false);
                m.setSafetyStock(BigDecimal.ZERO);
                materialMapper.insert(m);
            }
        }
    }

    private List<PurchaseQuotationItem> items(Long quotationId) {
        return quotationService.detail(quotationId).getItems();
    }

    private String status(Long quotationId) {
        return jdbc.queryForObject("SELECT status FROM pur_quotation WHERE id = ?", String.class, quotationId);
    }

    private BigDecimal totalOf(Long quotationId) {
        return jdbc.queryForObject("SELECT total_amount FROM pur_quotation WHERE id = ?",
                BigDecimal.class, quotationId);
    }

    private BigDecimal sumPo(List<PurchaseInTransitView> views) {
        return views.stream().map(PurchaseInTransitView::getPurchaseOrderQty)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal sumPr(List<PurchaseInTransitView> views) {
        return views.stream().map(PurchaseInTransitView::getRequisitionQty)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void assertDecimal(String want, BigDecimal actual) {
        assertDecimal(want, actual, "金额");
    }

    private void assertDecimal(String want, BigDecimal actual, String message) {
        assertNotNull(actual, message + "：取不到值");
        assertEquals(0, new BigDecimal(want).compareTo(actual),
                message + "（期望 " + want + "，实际 " + actual.toPlainString() + "）");
    }

    private BusinessException assertError(ErrorCode code, Runnable action, String messagePart) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), ex.getCode(), "错误码（" + messagePart + "）：" + ex.getMessage());
        assertTrue(ex.getMessage().contains(messagePart),
                "文案应包含「" + messagePart + "」，实际：" + ex.getMessage());
        return ex;
    }

    private void as() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null,
                        List.of(new SimpleGrantedAuthority("purchase:quotation"),
                                new SimpleGrantedAuthority("purchase:quotation:edit"),
                                new SimpleGrantedAuthority("purchase:quotation:submit"),
                                new SimpleGrantedAuthority("purchase:quotation:audit"),
                                new SimpleGrantedAuthority("purchase:quotation:convert"),
                                new SimpleGrantedAuthority("purchase:quotation:close"),
                                new SimpleGrantedAuthority("purchase:quotation:delete"),
                                new SimpleGrantedAuthority("purchase:order"))));
    }
}
