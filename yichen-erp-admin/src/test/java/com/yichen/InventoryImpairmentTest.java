package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.dto.BalanceSheetRow;
import com.yichen.finance.dto.BalanceSheetView;
import com.yichen.finance.dto.CashFlowIndirect;
import com.yichen.finance.dto.CashFlowIndirectRow;
import com.yichen.finance.dto.ImpairmentDocView;
import com.yichen.finance.dto.ImpairmentItemUpdateRequest;
import com.yichen.finance.dto.ImpairmentItemView;
import com.yichen.finance.dto.ImpairmentOverviewView;
import com.yichen.finance.dto.ImpairmentSkippedView;
import com.yichen.finance.dto.SubjectChange;
import com.yichen.finance.entity.FinInventoryImpairment;
import com.yichen.finance.entity.FinInventoryImpairmentItem;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinInventoryImpairmentItemMapper;
import com.yichen.finance.mapper.FinInventoryImpairmentMapper;
import com.yichen.finance.mapper.FinPeriodMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.BalanceSheetService;
import com.yichen.finance.service.CashFlowIndirectService;
import com.yichen.finance.service.InventoryImpairmentService;
import com.yichen.finance.service.check.ImpairmentNotProvisionedCheck;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesDeliveryMapper;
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
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 存货跌价准备与可变现净值（M73，{@code docs/inventory-impairment-design.md}）。
 *
 * <p>锁的是五件事：<b>四级取价链与「取不到就跳过」</b>（例 1~7）、
 * <b>单项计提不互相抵消</b>（例 8~10）、<b>差额方向与 0 不出凭证</b>（例 11~13）、
 * <b>期间/单据状态守卫</b>（例 14~21）、<b>对外口径同步</b>（例 22~25）。</p>
 *
 * <p>造数直接写 {@code inv_transaction} + {@code base_material} + {@code sales_delivery(_item)}：
 * 这四张表就是取数的全部来源，「流水怎么来的」在 M6/M40/M42/M44 已锁过，这里再造订单只会让用例变慢。
 * <b>出库行的 {@code cost_amount} 填正数</b>（真机约定：符号由 {@code quantity} 决定，金额取绝对值）。</p>
 */
class InventoryImpairmentTest extends PostgresIntegrationTest {

    private static final Long WH = 886101L;
    private static final Long CUSTOMER = 886201L;

    /** 有主数据售价 8（低于成本 10）→ 应跌价 */
    private static final Long MAT_A = 886001L;
    /** 有主数据售价 15（高于成本 10）→ 不跌价 */
    private static final Long MAT_B = 886002L;
    /** 无主数据售价，靠成交价取价 */
    private static final Long MAT_C = 886003L;
    /** 无主数据售价、无任何成交 → 必须跳过 */
    private static final Long MAT_D = 886004L;

    @Autowired private InventoryImpairmentService impairmentService;
    @Autowired private BalanceSheetService balanceSheetService;
    @Autowired private CashFlowIndirectService cashFlowIndirectService;
    @Autowired private ImpairmentNotProvisionedCheck impairmentCheck;
    @Autowired private FinInventoryImpairmentMapper docMapper;
    @Autowired private FinInventoryImpairmentItemMapper itemMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;
    @Autowired private FinPeriodMapper periodMapper;
    @Autowired private BaseMaterialMapper materialMapper;
    @Autowired private BaseWarehouseMapper warehouseMapper;
    @Autowired private InvTransactionMapper txMapper;
    @Autowired private SalesDeliveryMapper deliveryMapper;
    @Autowired private SalesDeliveryItemMapper deliveryItemMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(1L, null, List.of(
                        new SimpleGrantedAuthority("fin:impairment"),
                        new SimpleGrantedAuthority("fin:impairment:post"))));
        material(MAT_A, "IMP-A", "跌价物料A", "8");
        material(MAT_B, "IMP-B", "溢价物料B", "15");
        material(MAT_C, "IMP-C", "无主数据售价C", null);
        material(MAT_D, "IMP-D", "无价无成交D", null);
        BaseWarehouse w = new BaseWarehouse();
        w.setId(WH);
        w.setCode("IMP-WH");
        w.setName("跌价测试仓");
        w.setStatus("ENABLED");
        w.setDeleted(false);
        warehouseMapper.insert(w);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    // ------------------------------------------------------------ 取价链（例 1~7）

    @Test
    @DisplayName("1 全部物料取不到估计售价 → 抛 10001，不落空单")
    void noSalePriceSkipsAll() {
        in(MAT_D, "10", "100", at(period2()));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> impairmentService.generate(period2()));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("估计售价"), ex.getMessage());
        assertNull(findDoc(period2()), "不该落单");
    }

    @Test
    @DisplayName("2 部分物料取不到价 → 计入 skipped，其余正常计提")
    void partialSkip() {
        in(MAT_A, "100", "1000", at(period2()));
        in(MAT_D, "10", "100", at(period2()));

        ImpairmentDocView doc = impairmentService.generate(period2());
        assertEquals(1, doc.getItemCount());
        assertEquals(1, doc.getSkippedCount());

        ImpairmentOverviewView overview = impairmentService.overview(period2());
        assertEquals(1, overview.getSkipped().size());
        ImpairmentSkippedView skipped = overview.getSkipped().get(0);
        assertEquals(MAT_D, skipped.getMaterialId());
        assertEquals(ImpairmentSkippedView.REASON_NO_SALE_PRICE, skipped.getReason());
    }

    @Test
    @DisplayName("3 取价优先级：主数据 > 近12月均价 > 最近成交")
    void priceSourcePriority() {
        // A：有主数据 8，也有成交 9 → 用主数据
        in(MAT_A, "10", "100", at(period2()));
        deal(MAT_A, "5", "9", asOf(period2()).minusDays(10));
        // C：无主数据，近 12 月有成交 → DEAL_AVG
        in(MAT_C, "10", "100", at(period2()));
        deal(MAT_C, "5", "12", asOf(period2()).minusDays(20));
        impairmentService.generate(period2());

        ImpairmentItemView a = itemOf(period2(), MAT_A);
        assertEquals("SALE_PRICE", a.getPriceSource());
        assertEquals(0, new BigDecimal("8").compareTo(a.getEstimatedPrice()));

        ImpairmentItemView c = itemOf(period2(), MAT_C);
        assertEquals("DEAL_AVG", c.getPriceSource());
        assertEquals(0, new BigDecimal("12").compareTo(c.getEstimatedPrice()));
    }

    @Test
    @DisplayName("4 近 12 月加权均价 = 净额 / 净数量（多笔成交）")
    void dealAvgUsed() {
        in(MAT_C, "20", "200", at(period2()));
        deal(MAT_C, "10", "12", asOf(period2()).minusDays(30));
        deal(MAT_C, "10", "8", asOf(period2()).minusDays(20));

        impairmentService.generate(period2());
        ImpairmentItemView item = itemOf(period2(), MAT_C);
        assertEquals("DEAL_AVG", item.getPriceSource());
        assertEquals(0, new BigDecimal("10").compareTo(item.getEstimatedPrice()), "（120+80）/20 = 10");
        assertEquals(0, BigDecimal.ZERO.compareTo(item.getImpairmentAmount()), "成本 200 = NRV 10×20，不提");
    }

    @Test
    @DisplayName("5 无主数据、近 12 月无成交、历史有成交 → 走最近成交价")
    void dealLastFallback() {
        in(MAT_C, "10", "100", at(period2()));
        deal(MAT_C, "5", "6", asOf(period2()).minusMonths(30));

        impairmentService.generate(period2());
        ImpairmentItemView item = itemOf(period2(), MAT_C);
        assertEquals("DEAL_LAST", item.getPriceSource());
        assertEquals(0, new BigDecimal("6").compareTo(item.getEstimatedPrice()));
    }

    @Test
    @DisplayName("6 0 元赠品行不污染均价（按 price>0 过滤，不是 amount>0）")
    void zeroPriceDealNotPolluteAvg() {
        in(MAT_C, "20", "200", at(period2()));
        deal(MAT_C, "10", "10", asOf(period2()).minusDays(30));
        deal(MAT_C, "10", "0", asOf(period2()).minusDays(20));

        impairmentService.generate(period2());
        ImpairmentItemView item = itemOf(period2(), MAT_C);
        assertEquals(0, new BigDecimal("10").compareTo(item.getEstimatedPrice()), "0 元行被过滤，均价仍是 10");
    }

    @Test
    @DisplayName("7 期末之后的成交价不算进来：只有 asOf 之后的成交 → 取不到价而跳过")
    void afterAsOfDealIgnored() {
        in(MAT_A, "10", "100", at(period2()));   // 有主数据价，用来让整单不至于「全部跳过」
        in(MAT_C, "10", "100", at(period2()));
        deal(MAT_C, "5", "20", asOf(period2()).plusDays(3));

        ImpairmentDocView doc = impairmentService.generate(period2());
        assertEquals(1, doc.getItemCount());
        assertEquals(1, doc.getSkippedCount(), "期末之后的成交不能用来定价");
        assertEquals(MAT_C, impairmentService.overview(period2()).getSkipped().get(0).getMaterialId());
    }

    // ------------------------------------------------------------ 计提计算（例 8~10）

    @Test
    @DisplayName("8 单一物料跌价：100 件成本 1000、售价 8 → 应计提 200")
    void singleMaterialImpairment() {
        in(MAT_A, "100", "1000", at(period2()));

        ImpairmentDocView doc = impairmentService.generate(period2());
        assertEquals(1, doc.getItemCount());
        assertEquals(0, new BigDecimal("1000").compareTo(doc.getTotalCostAmount()));
        assertEquals(0, new BigDecimal("800").compareTo(doc.getTotalNrvAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(doc.getRequiredProvision()));
        assertEquals(0, new BigDecimal("200").compareTo(doc.getDeltaAmount()), "首次计提，已有余额 0");

        ImpairmentItemView item = doc.getItems().get(0);
        assertEquals(0, new BigDecimal("10").compareTo(item.getCostPrice()), "1000 / 100");
        assertEquals(0, new BigDecimal("8").compareTo(item.getNrvPrice()));
    }

    @Test
    @DisplayName("9 NRV 高于成本 → 应计提 0，不出现负数行")
    void nrvAboveCostNoImpairment() {
        in(MAT_B, "50", "500", at(period2()));

        ImpairmentDocView doc = impairmentService.generate(period2());
        assertEquals(1, doc.getItemCount(), "仍参与计算，只是不提");
        assertEquals(0, BigDecimal.ZERO.compareTo(doc.getRequiredProvision()));
        assertEquals(0, BigDecimal.ZERO.compareTo(doc.getItems().get(0).getImpairmentAmount()));
    }

    @Test
    @DisplayName("10 一亏一赚不允许互相抵消：A 亏 200、B 赚 250 → 应计提 200（不是 0）")
    void noOffsetBetweenMaterials() {
        in(MAT_A, "100", "1000", at(period2()));
        in(MAT_B, "50", "500", at(period2()));

        ImpairmentDocView doc = impairmentService.generate(period2());
        assertEquals(2, doc.getItemCount());
        assertEquals(0, new BigDecimal("200").compareTo(doc.getRequiredProvision()));
        assertEquals(0, BigDecimal.ZERO.compareTo(doc.getItems().stream()
                .filter(i -> MAT_B.equals(i.getMaterialId()))
                .findFirst().orElseThrow().getImpairmentAmount()), "B 的 500−750 应被 max(0) 截断为 0");
    }

    // ------------------------------------------------------------ 记账（例 11~13）

    @Test
    @DisplayName("11 首次计提出凭证：借 6702 / 贷 1471，金额 = 应计提")
    void firstPostCreatesVoucher() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        ImpairmentDocView posted = impairmentService.post(doc.getId());

        assertEquals("POSTED", posted.getStatus());
        assertNotNull(posted.getVoucherId());
        List<FinVoucherLine> lines = linesOf(posted.getVoucherId());
        assertEquals(2, lines.size());
        FinVoucherLine debit = lines.stream().filter(l -> "6702".equals(l.getSubjectCode())).findFirst().orElseThrow();
        FinVoucherLine credit = lines.stream().filter(l -> "1471".equals(l.getSubjectCode())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("200").compareTo(debit.getDebitAmount()));
        assertEquals(0, new BigDecimal("200").compareTo(credit.getCreditAmount()));
    }

    @Test
    @DisplayName("12 二次计提差额为负 → 反向凭证：借 1471 / 贷 6702")
    void secondPostReverses() {
        // 上上月：100 件 1000 元、售价 8 → 提 200
        in(MAT_A, "100", "1000", at(period1()));
        ImpairmentDocView first = impairmentService.generate(period1());
        assertEquals(0, new BigDecimal("200").compareTo(first.getDeltaAmount()));
        impairmentService.post(first.getId());

        // 上月：卖出 50 件（成本 500）→ 剩 50 件 500 元、NRV 400 → 应提 100，已有 200 → 转回 100
        out(MAT_A, "50", "500", at(period2()));
        ImpairmentDocView second = impairmentService.generate(period2());
        assertEquals(0, new BigDecimal("100").compareTo(second.getRequiredProvision()));
        assertEquals(0, new BigDecimal("200").compareTo(second.getPreviousProvision()));
        assertEquals(0, new BigDecimal("-100").compareTo(second.getDeltaAmount()));

        ImpairmentDocView posted = impairmentService.post(second.getId());
        List<FinVoucherLine> lines = linesOf(posted.getVoucherId());
        FinVoucherLine debit = lines.stream().filter(l -> "1471".equals(l.getSubjectCode())).findFirst().orElseThrow();
        FinVoucherLine credit = lines.stream().filter(l -> "6702".equals(l.getSubjectCode())).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("100").compareTo(debit.getDebitAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(credit.getCreditAmount()));
    }

    @Test
    @DisplayName("13 差额为 0 → 不出凭证但单据置 POSTED（「本期无需计提」也要留痕）")
    void zeroDeltaNoVoucher() {
        in(MAT_B, "50", "500", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        assertEquals(0, BigDecimal.ZERO.compareTo(doc.getDeltaAmount()));

        ImpairmentDocView posted = impairmentService.post(doc.getId());
        assertEquals("POSTED", posted.getStatus());
        assertNull(posted.getVoucherId(), "0 金额不能塞给 FinanceService.post（会被「必须有正数金额」拒掉）");
        assertEquals(0L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, "INVENTORY_IMPAIRMENT")).longValue());
    }

    // ------------------------------------------------------------ 状态与期间守卫（例 14~21）

    @Test
    @DisplayName("14 已记账再 generate → 30002")
    void postedCannotRegenerate() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        impairmentService.post(doc.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> impairmentService.generate(period2()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("15 已记账再 post → 幂等返回同一张单，不重复出凭证")
    void postIdempotent() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        ImpairmentDocView first = impairmentService.post(doc.getId());
        ImpairmentDocView again = impairmentService.post(doc.getId());

        assertEquals(first.getVoucherId(), again.getVoucherId());
        assertEquals(1L, voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, "INVENTORY_IMPAIRMENT")).longValue());
    }

    @Test
    @DisplayName("16 草稿改估计售价 → 行与单据汇总同时重算，来源变 MANUAL")
    void updateItemRecalculates() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        Long itemId = doc.getItems().get(0).getId();

        ImpairmentItemUpdateRequest req = new ImpairmentItemUpdateRequest();
        req.setEstimatedPrice(new BigDecimal("5"));
        ImpairmentDocView updated = impairmentService.updateItem(doc.getId(), itemId, req);

        ImpairmentItemView item = updated.getItems().get(0);
        assertEquals("MANUAL", item.getPriceSource());
        assertEquals(0, new BigDecimal("5").compareTo(item.getNrvPrice()));
        assertEquals(0, new BigDecimal("500").compareTo(item.getImpairmentAmount()));
        assertEquals(0, new BigDecimal("500").compareTo(updated.getRequiredProvision()));
        assertEquals(0, new BigDecimal("500").compareTo(updated.getDeltaAmount()));
    }

    @Test
    @DisplayName("17 重新生成会覆盖手工值（回到自动取价）")
    void regenerateOverwritesManual() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        ImpairmentItemUpdateRequest req = new ImpairmentItemUpdateRequest();
        req.setEstimatedPrice(new BigDecimal("5"));
        impairmentService.updateItem(doc.getId(), doc.getItems().get(0).getId(), req);

        ImpairmentDocView regenerated = impairmentService.generate(period2());
        ImpairmentItemView item = regenerated.getItems().get(0);
        assertEquals("SALE_PRICE", item.getPriceSource());
        assertEquals(0, new BigDecimal("8").compareTo(item.getEstimatedPrice()));
    }

    @Test
    @DisplayName("18 期间已关账 → 30004（入口就挡，不等记账）")
    void closedPeriodRejected() {
        FinPeriod p = new FinPeriod();
        p.setPeriod(period2());
        p.setStatus("CLOSED");
        periodMapper.insert(p);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> impairmentService.generate(period2()));
        assertEquals(ErrorCode.PERIOD_CLOSED.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("19 对尚未结束的月份计提 → 10001（FinanceService.post 不校验未来日期，只能自己守）")
    void futurePeriodRejected() {
        String current = YearMonth.now().toString();
        BusinessException ex = assertThrows(BusinessException.class,
                () -> impairmentService.generate(current));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("尚未结束"), ex.getMessage());
    }

    @Test
    @DisplayName("20 同一期间重复生成 → 覆盖同一张单，明细不翻倍")
    void oneDocPerPeriod() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView first = impairmentService.generate(period2());
        ImpairmentDocView second = impairmentService.generate(period2());

        assertEquals(first.getId(), second.getId(), "重算覆盖而不是新建");
        assertEquals(1, itemMapper.selectCount(new LambdaQueryWrapper<FinInventoryImpairmentItem>()
                .eq(FinInventoryImpairmentItem::getImpairmentId, first.getId())).intValue(), "旧行逻辑删除，只剩新行");
    }

    @Test
    @DisplayName("21 作废后释放期间：CLOSED 不占唯一索引，可重新生成新单")
    void closeThenRegenerate() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView first = impairmentService.generate(period2());
        impairmentService.close(first.getId(), "测试作废");

        ImpairmentDocView second = impairmentService.generate(period2());
        assertFalse(first.getId().equals(second.getId()), "作废单不算有效单，应新建");
        assertEquals("DRAFT", second.getStatus());
    }

    @Test
    @DisplayName("22 物料全部卖光 → 允许生成全额转回单，1471 归零（D8：不逐笔结转，靠期末重算释放）")
    void soldOutReversesFully() {
        in(MAT_A, "100", "1000", at(period1()));
        ImpairmentDocView first = impairmentService.generate(period1());
        impairmentService.post(first.getId());

        out(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView second = impairmentService.generate(period2());
        assertEquals(0, second.getItemCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(second.getRequiredProvision()));
        assertEquals(0, new BigDecimal("-200").compareTo(second.getDeltaAmount()));

        ImpairmentDocView posted = impairmentService.post(second.getId());
        assertNotNull(posted.getVoucherId(), "转回要出凭证");
        assertEquals(0, BigDecimal.ZERO.compareTo(provisionBalance(asOf(period2()))), "1471 应归零");
    }

    // ------------------------------------------------------------ 对外口径（例 23~25）

    @Test
    @DisplayName("23 资产负债表存货行含 1471 备抵：存货净值 = 原值 − 跌价准备")
    void balanceSheetIncludesProvision() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        impairmentService.post(doc.getId());

        BalanceSheetView view = balanceSheetService.build(asOf(period2()));
        BalanceSheetRow inventory = view.getRows().stream()
                .filter(r -> "存货".equals(r.getName()))
                .findFirst().orElseThrow();
        // 流水口径存货 1000（无存货凭证时 1405 为 0，但 1471 有 200 贷方 → 存货行 = −200）
        assertEquals(0, new BigDecimal("-200").compareTo(inventory.getEndAmount()),
                "只有 1471 有凭证时存货行应为 −200（贷方备抵），说明 1471 已被计入本行");
        assertTrue(view.getUnmapped() == null || view.getUnmapped().stream()
                        .noneMatch(u -> "1471".equals(u.getCode())),
                "1471 不该再出现在未映射清单里");
    }

    @Test
    @DisplayName("24 间接法：1471 归入存货类营运资本，不掉进「其他」行")
    void indirectCashFlowMapsProvision() {
        in(MAT_A, "100", "1000", at(period2()));
        ImpairmentDocView doc = impairmentService.generate(period2());
        impairmentService.post(doc.getId());

        CashFlowIndirect indirect = cashFlowIndirectService.build(
                asOf(period2()).withDayOfMonth(1), asOf(period2()), BigDecimal.ZERO);
        List<SubjectChange> others = indirect.getOtherDetail();
        assertTrue(others == null || others.stream().noneMatch(c -> "1471".equals(c.getSubjectCode())),
                "1471 属于存货类营运资本，必须由 INVENTORY_CODES 兜住，不能进「其他」");
        // 计提 200 是非付现损失：净利润 −200，加回存货减少 200 → 经营净额 0
        assertEquals(0, BigDecimal.ZERO.compareTo(indirect.getOperatingNet()),
                "非付现减值应被存货类加回完全抵消");
    }

    @Test
    @DisplayName("25 关账检查项：有存货未计提 = 不通过；记账后通过；编码在全集里")
    void periodCloseCheckAppears() {
        assertTrue(PeriodCloseCheck.ALL_CODES.contains(PeriodCloseCheck.IMPAIRMENT_NOT_PROVISIONED),
                "没进 ALL_CODES 会让关账清单永远少这一项，用户看到假的「全绿」");

        in(MAT_A, "100", "1000", at(period2()));
        LocalDate from = asOf(period2()).withDayOfMonth(1);
        LocalDate to = asOf(period2()).plusDays(1);

        PeriodCloseCheckResult before = impairmentCheck.check(period2(), from, to);
        assertFalse(before.isPassed(), "有存货、没计提单 → 应提示");

        ImpairmentDocView doc = impairmentService.generate(period2());
        impairmentService.post(doc.getId());
        PeriodCloseCheckResult after = impairmentCheck.check(period2(), from, to);
        assertTrue(after.isPassed(), "已记账后应通过：" + after.getSummary());
    }

    // ------------------------------------------------------------ 造数

    private void material(Long id, String code, String name, String salePrice) {
        BaseMaterial m = new BaseMaterial();
        m.setId(id);
        m.setCode(code);
        m.setName(name);
        m.setUnit("PCS");
        m.setCategory("FINISHED");
        m.setStatus("ENABLED");
        m.setTracking("NONE");
        m.setSalePrice(salePrice == null ? null : new BigDecimal(salePrice));
        m.setDeleted(false);
        materialMapper.insert(m);
    }

    private void in(Long materialId, String qty, String cost, LocalDateTime time) {
        tx(materialId, qty, cost, "RECEIVE_IN", time);
    }

    private void out(Long materialId, String qty, String cost, LocalDateTime time) {
        tx(materialId, "-" + qty, cost, "SALE_OUT", time);
    }

    /** 出库行 cost_amount 填正数：符号由 quantity 决定（真机约定，见 DESIGN D1） */
    private void tx(Long materialId, String qty, String cost, String transType, LocalDateTime time) {
        InvTransaction t = new InvTransaction();
        t.setId(IdWorker.getId());
        t.setMaterialId(materialId);
        t.setWarehouseId(WH);
        t.setBatchNo("B1");
        t.setTransType(transType);
        t.setBizType("TEST");
        t.setBizNo("IMP-" + transType);
        t.setQuantity(new BigDecimal(qty));
        t.setCostAmount(new BigDecimal(cost));
        t.setStockStatus("UNRESTRICTED");
        t.setTransTime(time);
        t.setDeleted(false);
        txMapper.insert(t);
    }

    /** 造一张已审核的销售出库单 + 一行成交价 */
    private void deal(Long materialId, String qty, String price, LocalDate date) {
        SalesDelivery d = new SalesDelivery();
        d.setId(IdWorker.getId());
        d.setOrderId(IdWorker.getId());
        d.setOrderNo("SO-IMP");
        d.setCustomerId(CUSTOMER);
        d.setWarehouseId(WH);
        d.setDeliveryDate(date);
        d.setTotalQty(new BigDecimal(qty));
        d.setStatus("APPROVED");
        d.setDeleted(false);
        deliveryMapper.insert(d);

        SalesDeliveryItem item = new SalesDeliveryItem();
        item.setId(IdWorker.getId());
        item.setDeliveryId(d.getId());
        item.setOrderItemId(IdWorker.getId());
        item.setMaterialId(materialId);
        item.setBatchNo("B1");
        item.setQuantity(new BigDecimal(qty));
        item.setPrice(new BigDecimal(price));
        item.setAmount(new BigDecimal(qty).multiply(new BigDecimal(price)));
        item.setReturnedQty(BigDecimal.ZERO);
        item.setRowStatus("NORMAL");
        item.setDeleted(false);
        deliveryItemMapper.insert(item);
    }

    // ------------------------------------------------------------ 查询辅助

    private LocalDateTime at(String period) {
        return asOf(period).atTime(10, 0);
    }

    private LocalDate asOf(String period) {
        return YearMonth.parse(period).atEndOfMonth();
    }

    private String period1() {
        return YearMonth.now().minusMonths(2).toString();
    }

    private String period2() {
        return YearMonth.now().minusMonths(1).toString();
    }

    private FinInventoryImpairment findDoc(String period) {
        return docMapper.selectOne(new LambdaQueryWrapper<FinInventoryImpairment>()
                .eq(FinInventoryImpairment::getPeriod, period)
                .ne(FinInventoryImpairment::getStatus, FinInventoryImpairment.STATUS_CLOSED)
                .last("LIMIT 1"));
    }

    private ImpairmentItemView itemOf(String period, Long materialId) {
        ImpairmentDocView doc = impairmentService.detail(findDoc(period).getId());
        return doc.getItems().stream()
                .filter(i -> materialId.equals(i.getMaterialId()))
                .findFirst().orElseThrow(() -> new AssertionError("找不到物料 " + materialId + " 的明细行"));
    }

    private List<FinVoucherLine> linesOf(Long voucherId) {
        return voucherLineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucherId)
                .orderByAsc(FinVoucherLine::getLineNo));
    }

    /** 1471 贷方余额（正数） */
    private BigDecimal provisionBalance(LocalDate asOf) {
        BigDecimal net = BigDecimal.ZERO;
        for (FinVoucherLine line : voucherLineMapper.selectList(null)) {
            FinVoucher v = voucherMapper.selectById(line.getVoucherId());
            if (v == null || !"POSTED".equals(v.getStatus()) || v.getVoucherDate() == null
                    || v.getVoucherDate().isAfter(asOf)) {
                continue;
            }
            if ("1471".equals(line.getSubjectCode())) {
                BigDecimal debit = line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount();
                BigDecimal credit = line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount();
                net = net.add(credit.subtract(debit));
            }
        }
        return net.setScale(4, java.math.RoundingMode.HALF_UP);
    }
}
