package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.PrepaymentApplyRequest;
import com.yichen.finance.dto.PrepaymentBalanceRow;
import com.yichen.finance.dto.PrepaymentSaveRequest;
import com.yichen.finance.dto.PrepaymentView;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinPrepayment;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinPrepaymentMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.PrepaymentService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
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
 * M64 委外加工费预付款（设计见 docs/prepayment-design.md）。
 *
 * <p>三条口径锁在这里：
 * <ol>
 *   <li>登记即记账 借 1123 / 贷 1001|1002，冲抵 借 2202 / 贷 1123；</li>
 *   <li>冲抵走 fin_settlement(method=PREPAY)，所以「已付」口径不需要新算一遍；</li>
 *   <li>作废分两层：未冲抵可作废、已冲抵必须先作废冲抵，钱退回预付余额（不回银行）。</li>
 * </ol>
 */
class PrepaymentTest extends PostgresIntegrationTest {

    private static final Long SUPPLIER = 995101L;
    private static final Long OTHER_SUPPLIER = 995102L;
    private static final Long USER = 995199L;
    private static final LocalDate TODAY = LocalDate.now();

    @Autowired private PrepaymentService prepaymentService;
    @Autowired private ArapService arapService;
    @Autowired private FinanceService financeService;
    @Autowired private FinPrepaymentMapper prepaymentMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinPayableMapper payableMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;
    @Autowired private BaseSupplierMapper supplierMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                USER, null, List.of(new SimpleGrantedAuthority("fin:prepayment:view"))));
        supplier(SUPPLIER, "SUP-M64-A", "M64 预付供应商 A");
        supplier(OTHER_SUPPLIER, "SUP-M64-B", "M64 预付供应商 B");
    }

    // ------------------------------------------------------------ 1 登记与记账

    @Test
    @DisplayName("登记预付 500：借 1123 / 贷 1002，状态 OPEN，余额 500")
    void createPostsVoucher() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");

        assertEquals(FinPrepayment.STATUS_OPEN, pp.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(pp.getAppliedAmount()), "新登记的预付已冲抵应为 0");
        assertEquals(0, new BigDecimal("500").compareTo(pp.unappliedAmount()), "未冲抵应等于金额");
        assertTrue(pp.getDocNo().startsWith("YFK"), "单号前缀应为 YFK，实际 " + pp.getDocNo());

        FinVoucher v = voucherOf(PrepaymentService.BIZ_TYPE_PREPAYMENT, pp.getId());
        assertNotNull(v, "登记预付必须记账");
        assertEquals("POSTED", v.getStatus());
        assertEquals(0, new BigDecimal("500").compareTo(line(v, "1123").getDebitAmount()));
        assertEquals(0, new BigDecimal("500").compareTo(line(v, "1002").getCreditAmount()));
    }

    @Test
    @DisplayName("现金预付：贷 1001 库存现金")
    void cashPrepayUsesCashSubject() {
        FinPrepayment pp = create(SUPPLIER, "300", "CASH");
        FinVoucher v = voucherOf(PrepaymentService.BIZ_TYPE_PREPAYMENT, pp.getId());
        assertEquals(0, new BigDecimal("300").compareTo(line(v, "1001").getCreditAmount()));
        assertEquals(0, new BigDecimal("300").compareTo(line(v, "1123").getDebitAmount()));
    }

    @Test
    @DisplayName("金额 ≤ 0 → 10001，且不留单据")
    void invalidAmountRejected() {
        BusinessException e = assertThrows(BusinessException.class, () -> create(SUPPLIER, "0", "BANK"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertEquals(0, prepaymentMapper.selectCount(new LambdaQueryWrapper<>()));
    }

    @Test
    @DisplayName("供应商不存在 → 10004（防止把预付挂到不存在的供应商）")
    void unknownSupplierRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> create(888888888L, "100", "BANK"));
        assertEquals(ErrorCode.NOT_FOUND.getCode(), e.getCode());
    }

    // ------------------------------------------------------------ 2 冲抵

    @Test
    @DisplayName("冲抵 200：应付 settled_amount 增加、状态 PARTIAL、预付变 PARTIAL")
    void applyIncreasesPayableSettled() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");

        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "200"));

        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals("PARTIAL", after.getStatus());
        assertEquals(0, new BigDecimal("200").compareTo(after.getSettledAmount()));

        FinPrepayment ppAfter = prepaymentMapper.selectById(pp.getId());
        assertEquals(FinPrepayment.STATUS_PARTIAL, ppAfter.getStatus());
        assertEquals(0, new BigDecimal("200").compareTo(ppAfter.getAppliedAmount()));
        assertEquals(0, new BigDecimal("300").compareTo(ppAfter.unappliedAmount()));
    }

    @Test
    @DisplayName("冲抵凭证：借 2202 / 贷 1123，且流水记下 prepayment_id")
    void applyPostsVoucher() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");
        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "200"));

        FinSettlement s = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getPrepaymentId, pp.getId()));
        assertNotNull(s, "冲抵必须写核销流水");
        assertEquals("PAY", s.getSettleType());
        assertEquals(FinPrepayment.METHOD_PREPAY, s.getMethod());
        assertEquals(ap.getId(), s.getTargetId());

        FinVoucher v = voucherOf(ArapService.BIZ_TYPE_PAYMENT, s.getId());
        assertNotNull(v, "冲抵必须记账");
        assertEquals(0, new BigDecimal("200").compareTo(line(v, "2202").getDebitAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(line(v, "1123").getCreditAmount()));
    }

    @Test
    @DisplayName("超过预付余额 → 10001，文案说「预付」")
    void applyOverBalanceRejected() {
        FinPrepayment pp = create(SUPPLIER, "100", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");
        BusinessException e = assertThrows(BusinessException.class,
                () -> prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "150")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("预付未冲抵余额"), "实际文案：" + e.getMessage());
        assertEquals(0, payableMapper.selectById(ap.getId()).getSettledAmount().signum());
    }

    @Test
    @DisplayName("超过应付未结 → 10001，文案说「应付未结」")
    void applyOverPayableRejected() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "100");
        BusinessException e = assertThrows(BusinessException.class,
                () -> prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "150")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("应付未结金额"), "实际文案：" + e.getMessage());
        assertEquals(0, prepaymentMapper.selectById(pp.getId()).getAppliedAmount().signum());
    }

    @Test
    @DisplayName("别的供应商的应付 → 10001")
    void applyCrossSupplierRejected() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(OTHER_SUPPLIER, "500");
        BusinessException e = assertThrows(BusinessException.class,
                () -> prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "100")));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("供应商"), "实际文案：" + e.getMessage());
    }

    @Test
    @DisplayName("300+200 两次冲完：预付 CLOSED、应付 SETTLED")
    void applyTwiceUntilClosed() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");

        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "300"));
        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "200"));

        assertEquals(FinPrepayment.STATUS_CLOSED, prepaymentMapper.selectById(pp.getId()).getStatus());
        FinPayable after = payableMapper.selectById(ap.getId());
        assertEquals("SETTLED", after.getStatus());
        assertEquals(0, new BigDecimal("500").compareTo(after.getSettledAmount()));
        assertEquals(2, settlementMapper.selectCount(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getPrepaymentId, pp.getId())));
    }

    // ------------------------------------------------------------ 3 作废

    @Test
    @DisplayName("作废未冲抵预付：借 1002 / 贷 1123，状态 VOID")
    void voidOpenReversesVoucher() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        prepaymentService.voidPrepayment(pp.getId(), "供应商退回定金");

        assertEquals(FinPrepayment.STATUS_VOID, prepaymentMapper.selectById(pp.getId()).getStatus());
        FinVoucher v = voucherOf(PrepaymentService.BIZ_TYPE_PREPAYMENT_REVERSAL, pp.getId());
        assertNotNull(v, "作废必须出反向凭证");
        assertEquals(0, new BigDecimal("500").compareTo(line(v, "1002").getDebitAmount()));
        assertEquals(0, new BigDecimal("500").compareTo(line(v, "1123").getCreditAmount()));
        // 原凭证不 void：原付款可能落在已关账月份（与 M45 同理由）
        assertEquals("POSTED", voucherOf(PrepaymentService.BIZ_TYPE_PREPAYMENT, pp.getId()).getStatus());
    }

    @Test
    @DisplayName("已冲抵的预付不能作废 → 30002，提示先作废冲抵")
    void voidAppliedRejected() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");
        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "200"));

        BusinessException e = assertThrows(BusinessException.class,
                () -> prepaymentService.voidPrepayment(pp.getId(), null));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("先作废对应的冲抵记录"), "实际文案：" + e.getMessage());
        assertNotEquals(FinPrepayment.STATUS_VOID, prepaymentMapper.selectById(pp.getId()).getStatus());
    }

    @Test
    @DisplayName("作废冲抵：预付余额回退、应付回退、红冲凭证 借 1123 / 贷 2202")
    void reverseApplyRestoresBalance() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");
        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "200"));
        FinSettlement s = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getPrepaymentId, pp.getId()));

        arapService.reverseSettlement(s.getId());

        FinPrepayment ppAfter = prepaymentMapper.selectById(pp.getId());
        assertEquals(FinPrepayment.STATUS_OPEN, ppAfter.getStatus(), "冲抵作废后预付应回到 OPEN");
        assertEquals(0, BigDecimal.ZERO.compareTo(ppAfter.getAppliedAmount()));
        assertEquals(0, new BigDecimal("500").compareTo(ppAfter.unappliedAmount()));

        FinPayable apAfter = payableMapper.selectById(ap.getId());
        assertEquals(0, BigDecimal.ZERO.compareTo(apAfter.getSettledAmount()));
        assertEquals("OPEN", apAfter.getStatus());

        FinVoucher v = voucherOf(ArapService.BIZ_TYPE_SETTLE_REVERSAL, s.getId());
        assertNotNull(v, "作废冲抵必须出红冲凭证");
        assertEquals(0, new BigDecimal("200").compareTo(line(v, "1123").getDebitAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(line(v, "2202").getCreditAmount()));
    }

    // ------------------------------------------------------------ 4 报表口径与余额

    @Test
    @DisplayName("M62 结算页「已付」含预付冲抵：settledMap 自动认，不需要新口径")
    void settlementPageIncludesPrepay() {
        FinPrepayment pp = create(SUPPLIER, "500", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");
        prepaymentService.apply(pp.getId(), applyReq(ap.getId(), "200"));

        var settled = arapService.settledMap("PAY", List.of(ap.getId()), TODAY);
        assertEquals(0, new BigDecimal("200").compareTo(settled.getOrDefault(ap.getId(), BigDecimal.ZERO)),
                "结算页的「已付」必须包含预付冲抵额");
        // 现金/银行科目没有因为冲抵再动一次（钱在登记预付时就出去了）
        FinSettlement s = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getPrepaymentId, pp.getId()));
        FinVoucher v = voucherOf(ArapService.BIZ_TYPE_PAYMENT, s.getId());
        assertTrue(voucherLines(v).stream().noneMatch(l -> "1001".equals(l.getSubjectCode())
                || "1002".equals(l.getSubjectCode())), "冲抵不应再动现金/银行科目");
    }

    @Test
    @DisplayName("余额表按供应商汇总：未冲抵 = 金额 − 已冲抵，作废单不计")
    void balanceGroupsBySupplier() {
        FinPrepayment a1 = create(SUPPLIER, "500", "BANK");
        create(SUPPLIER, "300", "BANK");
        FinPayable ap = payable(SUPPLIER, "500");
        prepaymentService.apply(a1.getId(), applyReq(ap.getId(), "200"));
        // 另一供应商一笔，作废后不应出现在余额表里
        FinPrepayment voided = create(OTHER_SUPPLIER, "400", "BANK");
        prepaymentService.voidPrepayment(voided.getId(), "退回");

        List<PrepaymentBalanceRow> rows = prepaymentService.balance();
        PrepaymentBalanceRow rowA = rows.stream().filter(r -> SUPPLIER.equals(r.getSupplierId()))
                .findFirst().orElseThrow(() -> new AssertionError("供应商 A 应出现在余额表"));
        assertEquals(0, new BigDecimal("800").compareTo(rowA.getTotalAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(rowA.getAppliedAmount()));
        assertEquals(0, new BigDecimal("600").compareTo(rowA.getUnappliedAmount()));
        assertEquals(2, rowA.getCount());
        assertTrue(rows.stream().noneMatch(r -> OTHER_SUPPLIER.equals(r.getSupplierId())),
                "已作废的预付单不应占用供应商余额");
    }

    // ------------------------------------------------------------ 辅助

    private FinPrepayment create(Long supplierId, String amount, String method) {
        PrepaymentSaveRequest req = new PrepaymentSaveRequest();
        req.setSupplierId(supplierId);
        req.setPrepayDate(TODAY);
        req.setAmount(new BigDecimal(amount));
        req.setMethod(method);
        req.setRemark("M64 测试");
        return prepaymentService.create(req);
    }

    private PrepaymentApplyRequest applyReq(Long payableId, String amount) {
        PrepaymentApplyRequest req = new PrepaymentApplyRequest();
        req.setPayableId(payableId);
        req.setAmount(new BigDecimal(amount));
        req.setSettleDate(TODAY);
        req.setRemark("M64 冲抵");
        return req;
    }

    private FinPayable payable(Long supplierId, String amount) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(supplierId);
        req.setBizType("SUBCONTRACT_RECEIPT");
        req.setBizId(System.nanoTime());
        req.setBizNo("SCR-M64-TEST");
        req.setAmount(new BigDecimal(amount));
        req.setDueDate(TODAY.plusDays(30));
        return arapService.ensurePayable(req);
    }

    private FinVoucher voucherOf(String bizType, Long bizId) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, bizType)
                .eq(FinVoucher::getBizId, bizId)
                .last("LIMIT 1"));
    }

    private List<FinVoucherLine> voucherLines(FinVoucher voucher) {
        assertNotNull(voucher, "凭证不存在");
        return voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId()));
    }

    private FinVoucherLine line(FinVoucher voucher, String subjectCode) {
        List<FinVoucherLine> lines = voucherLines(voucher).stream()
                .filter(l -> subjectCode.equals(l.getSubjectCode())).toList();
        assertEquals(1, lines.size(), "应有且仅有一条 " + subjectCode + " 分录");
        return lines.get(0);
    }

    private void supplier(Long id, String code, String name) {
        if (supplierMapper.selectById(id) != null) {
            return;
        }
        BaseSupplier s = new BaseSupplier();
        s.setId(id);
        s.setCode(code);
        s.setName(name);
        s.setStatus("ENABLED");
        s.setDeleted(false);
        supplierMapper.insert(s);
    }
}
