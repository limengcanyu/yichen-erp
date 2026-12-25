package com.yichen;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.CollectionFollowUpResult;
import com.yichen.finance.dto.CollectionFollowUpRow;
import com.yichen.finance.dto.CollectionLogRequest;
import com.yichen.finance.dto.CollectionLogView;
import com.yichen.finance.dto.CollectionUpdateRequest;
import com.yichen.finance.entity.FinCollectionLog;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinCollectionLogMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.CollectionLogService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M85 催收记录与承诺还款（设计见 docs/collection-log-design.md）。
 *
 * <p>三条最值钱的用例，写错任何一条清单都会长期给错结论而没人发现：
 * <ul>
 *   <li><b>T12 基线</b>：承诺判定要减掉催收前的已收。用「到承诺日累计 ≥ 承诺额」会把
 *       只付了一半的单判成已兑现；</li>
 *   <li><b>T13 作废回退</b>：承诺日收款 → 已兑现 → 那笔核销作废 → 必须退回违约。
 *       这条锁住「状态不落库」（D2）；落库方案过不了它；</li>
 *   <li><b>T17 当前承诺取最新</b>：旧承诺 BROKEN、新承诺 KEPT 时不能把单据再顶进违约清单。</li>
 * </ul>
 */
class CollectionLogTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now();
    private static final AtomicLong BIZ_ID = new AtomicLong(8850000L);
    private static final AtomicLong DOC_SEQ = new AtomicLong(8850L);

    private static final Long CUS_X = 993001L;
    private static final Long CUS_Y = 993002L;
    private static final Long CUS_Z = 993003L;

    @Autowired private CollectionLogService collectionLogService;
    @Autowired private ArapService arapService;
    @Autowired private FinReceivableMapper receivableMapper;
    @Autowired private FinSettlementMapper settlementMapper;
    @Autowired private FinCollectionLogMapper logMapper;
    @Autowired private BaseCustomerMapper customerMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        // base_customer 不在 KEEP_TABLES 里，每个用例前被 TRUNCATE，必须现建
        seedCustomer(CUS_X, "COLL-CUS-X", "催收客户X");
        seedCustomer(CUS_Y, "COLL-CUS-Y", "催收客户Y");
        seedCustomer(CUS_Z, "COLL-CUS-Z", "催收客户Z");
    }

    // ------------------------------------------------------------ 建记录

    @Test
    @DisplayName("T1 无承诺的催收记录可建，状态 NONE")
    void createWithoutPromise() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));

        CollectionLogView v = collectionLogService.create(req(ar, TODAY.minusDays(2), "PHONE", null, null));

        assertNotNull(v.getId());
        assertEquals("PHONE", v.getMethod());
        assertEquals("电话", v.getMethodLabel());
        assertEquals(CollectionLogView.PROMISE_NONE, v.getPromiseStatus());
        assertNull(v.getPromiseDays());
        assertEquals("催收客户X", v.getCustomerName());
        assertNotNull(v.getReceivableDocNo(), "应收单号要回填，跨单查看时不认错单");
    }

    @Test
    @DisplayName("T2 带承诺可建，状态 PENDING 且剩余天数正确")
    void createWithPromise() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));

        CollectionLogView v = collectionLogService.create(
                req(ar, TODAY.minusDays(1), "WECHAT", TODAY.plusDays(3), new BigDecimal("60")));

        assertEquals(CollectionLogView.PROMISE_PENDING, v.getPromiseStatus());
        assertEquals(3, v.getPromiseDays());
        assertEquals(0, new BigDecimal("60").compareTo(v.getPromiseAmount()));
    }

    @Test
    @DisplayName("T3 承诺金额超过未结 → 10001，文案带未结金额")
    void promiseExceedsOutstanding() {
        FinReceivable ar = receivable(CUS_X, "66", TODAY.minusDays(30), TODAY.minusDays(1));

        BusinessException ex = assertThrows(BusinessException.class, () -> collectionLogService.create(
                req(ar, TODAY, "PHONE", TODAY.plusDays(3), new BigDecimal("100"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("66.00"), "文案要告诉用户到底能承诺多少：" + ex.getMessage());
    }

    @Test
    @DisplayName("T4 只填承诺日期 → 10001")
    void halfPromiseRejected() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));

        BusinessException ex = assertThrows(BusinessException.class, () -> collectionLogService.create(
                req(ar, TODAY, "PHONE", TODAY.plusDays(3), null)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("同时"));
    }

    @Test
    @DisplayName("T5 承诺日期早于催收日期 → 10001")
    void promiseBeforeCollect() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));

        BusinessException ex = assertThrows(BusinessException.class, () -> collectionLogService.create(
                req(ar, TODAY, "PHONE", TODAY.minusDays(1), new BigDecimal("50"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("T6 催收日期当天已结清 → 30002")
    void collectOnSettledDay() {
        FinReceivable ar = receivable(CUS_X, "50", TODAY.minusDays(30), TODAY.minusDays(1));
        receive(ar, "50", TODAY.minusDays(3));

        BusinessException ex = assertThrows(BusinessException.class, () -> collectionLogService.create(
                req(ar, TODAY, "PHONE", null, null)));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已结清"));
    }

    @Test
    @DisplayName("T6b 已结清的应收仍可补录结清前的催收（按 collectDate 时点判）")
    void backfillBeforeSettled() {
        FinReceivable ar = receivable(CUS_X, "50", TODAY.minusDays(30), TODAY.minusDays(1));
        receive(ar, "50", TODAY.minusDays(3));

        // 收清之前确实还欠着，这条补录合法——按「今天的未结额」拦会把它误杀
        CollectionLogView v = collectionLogService.create(
                req(ar, TODAY.minusDays(5), "PHONE", TODAY.minusDays(2), new BigDecimal("50")));
        assertNotNull(v.getId());
        // 收款日（-3）早于承诺日（-2）→ 已兑现；若上限按今天的未结额（0）算，这条根本建不进来
        assertEquals(CollectionLogView.PROMISE_KEPT, v.getPromiseStatus());
    }

    // ------------------------------------------------------------ 列表

    @Test
    @DisplayName("T7 催收历史按日期倒序")
    void listOrderedByDateDesc() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        collectionLogService.create(req(ar, TODAY.minusDays(9), "PHONE", null, null));
        collectionLogService.create(req(ar, TODAY.minusDays(2), "VISIT", null, null));
        collectionLogService.create(req(ar, TODAY.minusDays(5), "EMAIL", null, null));

        List<CollectionLogView> list = collectionLogService.list(ar.getId(), null);
        assertEquals(3, list.size());
        assertEquals(TODAY.minusDays(2), list.get(0).getCollectDate());
        assertEquals(TODAY.minusDays(5), list.get(1).getCollectDate());
        assertEquals(TODAY.minusDays(9), list.get(2).getCollectDate());
    }

    // ------------------------------------------------------------ 承诺状态

    @Test
    @DisplayName("T8 承诺日在未来 → PENDING，天数 = 差值")
    void pendingWhenFuture() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        CollectionLogView v = collectionLogService.create(
                req(ar, TODAY, "PHONE", TODAY.plusDays(10), new BigDecimal("100")));

        assertEquals(CollectionLogView.PROMISE_PENDING, v.getPromiseStatus());
        assertEquals(10, v.getPromiseDays());
    }

    @Test
    @DisplayName("T9 承诺日前收足 → KEPT")
    void keptWhenPaidBeforePromise() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        collectionLogService.create(req(ar, TODAY.minusDays(10), "PHONE", TODAY.minusDays(5), new BigDecimal("100")));
        receive(ar, "100", TODAY.minusDays(6));

        CollectionLogView v = collectionLogService.list(ar.getId(), null).get(0);
        assertEquals(CollectionLogView.PROMISE_KEPT, v.getPromiseStatus());
        assertNull(v.getPromiseDays(), "已兑现没有「还剩/已过期」天数");
    }

    @Test
    @DisplayName("T10 承诺日已过仍未收 → BROKEN，天数 = 过期天数")
    void brokenWhenOverdue() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        collectionLogService.create(req(ar, TODAY.minusDays(10), "PHONE", TODAY.minusDays(5), new BigDecimal("100")));

        CollectionLogView v = collectionLogService.list(ar.getId(), null).get(0);
        assertEquals(CollectionLogView.PROMISE_BROKEN, v.getPromiseStatus());
        assertEquals(5, v.getPromiseDays());
    }

    @Test
    @DisplayName("T11 部分履行仍 BROKEN")
    void partialPaymentStillBroken() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        collectionLogService.create(req(ar, TODAY.minusDays(10), "PHONE", TODAY.minusDays(5), new BigDecimal("100")));
        receive(ar, "60", TODAY.minusDays(6));

        assertEquals(CollectionLogView.PROMISE_BROKEN,
                collectionLogService.list(ar.getId(), null).get(0).getPromiseStatus());
    }

    @Test
    @DisplayName("T12 判定要减掉催收前已收：已收 40 + 之后收 30 < 承诺 60 → BROKEN")
    void baselineSubtractsEarlierPayment() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(40), TODAY.minusDays(1));
        // 催收之前就已经收了 40
        receive(ar, "40", TODAY.minusDays(20));
        // 催收时点未结 60，承诺 60，承诺日今天-5
        collectionLogService.create(req(ar, TODAY.minusDays(10), "PHONE", TODAY.minusDays(5), new BigDecimal("60")));
        // 承诺日之前只收 30
        receive(ar, "30", TODAY.minusDays(6));

        // 正确：70 − 40 = 30 < 60 → 违约。若错用「累计 ≥ 承诺额」（70 ≥ 60）会误判已兑现
        CollectionLogView v = collectionLogService.list(ar.getId(), null).get(0);
        assertEquals(CollectionLogView.PROMISE_BROKEN, v.getPromiseStatus(),
                "差值 30 < 承诺 60，必须判违约；判成已兑现说明没减基线");
    }

    @Test
    @DisplayName("T13 核销作废后承诺状态自己退回违约（状态不落库的证明）")
    void reversalRevertsPromiseStatus() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(40), TODAY.minusDays(1));
        collectionLogService.create(req(ar, TODAY.minusDays(10), "PHONE", TODAY.minusDays(3), new BigDecimal("100")));
        FinSettlement s = receive(ar, "100", TODAY.minusDays(4));

        assertEquals(CollectionLogView.PROMISE_KEPT,
                collectionLogService.list(ar.getId(), null).get(0).getPromiseStatus());

        // 作废那笔核销（模型上只需 status + reversed_date；落库方案在这里就退不回去了）
        jdbc.update("UPDATE fin_settlement SET status = 'REVERSED', reversed_date = ? WHERE id = ?",
                TODAY, s.getId());

        assertEquals(CollectionLogView.PROMISE_BROKEN,
                collectionLogService.list(ar.getId(), null).get(0).getPromiseStatus(),
                "核销作废后承诺日已无收款，必须退回违约");
    }

    // ------------------------------------------------------------ 改 / 删

    @Test
    @DisplayName("T14 有承诺不能删、无承诺可删")
    void deleteOnlyWithoutPromise() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        CollectionLogView withPromise = collectionLogService.create(
                req(ar, TODAY.minusDays(5), "PHONE", TODAY.plusDays(3), new BigDecimal("50")));
        CollectionLogView plain = collectionLogService.create(req(ar, TODAY.minusDays(4), "PHONE", null, null));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> collectionLogService.delete(withPromise.getId()));
        assertEquals(ErrorCode.INVALID_DOC_STATUS.getCode(), ex.getCode());

        collectionLogService.delete(plain.getId());
        List<CollectionLogView> left = collectionLogService.list(ar.getId(), null);
        assertEquals(1, left.size());
        assertEquals(withPromise.getId(), left.get(0).getId());
    }

    @Test
    @DisplayName("T14b 改只动描述性字段：能清空 content，日期与承诺不动")
    void updateOnlyDescriptiveFields() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        CollectionLogView v = collectionLogService.create(
                req(ar, TODAY.minusDays(5), "PHONE", TODAY.plusDays(3), new BigDecimal("50")));
        jdbc.update("UPDATE fin_collection_log SET content = '客户说下周付' WHERE id = ?", v.getId());

        CollectionUpdateRequest req = new CollectionUpdateRequest();
        req.setContent(null);          // 显式清空
        req.setContact("王经理");
        CollectionLogView after = collectionLogService.update(v.getId(), req);

        assertNull(after.getContent(), "updateById 会跳过 null，这里必须能真清空（坑 16）");
        assertEquals("王经理", after.getContact());
        assertEquals(TODAY.minusDays(5), after.getCollectDate(), "催收日期是事实，不能被改");
        assertEquals(0, new BigDecimal("50").compareTo(after.getPromiseAmount()), "承诺不能被改");
    }

    // ------------------------------------------------------------ 待跟进清单

    @Test
    @DisplayName("T15 清单三类齐全且按 BROKEN → DUE_SOON → NEVER 排序")
    void followUpThreeKindsInOrder() {
        // BROKEN：承诺过期未付
        FinReceivable broken = receivable(CUS_X, "100", TODAY.minusDays(40), TODAY.minusDays(20));
        collectionLogService.create(req(broken, TODAY.minusDays(15), "PHONE", TODAY.minusDays(5), new BigDecimal("100")));
        // DUE_SOON：承诺 3 天后到期
        FinReceivable dueSoon = receivable(CUS_Y, "200", TODAY.minusDays(10), TODAY.minusDays(2));
        collectionLogService.create(req(dueSoon, TODAY.minusDays(1), "PHONE", TODAY.plusDays(3), new BigDecimal("200")));
        // NEVER：逾期且从未催收
        FinReceivable never = receivable(CUS_Z, "300", TODAY.minusDays(60), TODAY.minusDays(30));

        CollectionFollowUpResult r = collectionLogService.followUp(7, null, 200);

        assertEquals(3, r.getTotal());
        assertEquals(1, r.getBrokenCount());
        assertEquals(1, r.getDueSoonCount());
        assertEquals(1, r.getNeverCount());
        assertEquals(List.of("BROKEN", "DUE_SOON", "NEVER"),
                r.getRows().stream().map(CollectionFollowUpRow::getKind).toList());

        CollectionFollowUpRow neverRow = r.getRows().get(2);
        assertEquals(never.getId(), neverRow.getReceivableId());
        assertEquals(30, neverRow.getOverdueDays());
        assertEquals(0, neverRow.getCollectCount());
        assertEquals(0, new BigDecimal("300").compareTo(neverRow.getOutstanding()));
    }

    @Test
    @DisplayName("T16 已结清的应收不出现在清单（哪怕承诺违约过）")
    void settledNotInFollowUp() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(40), TODAY.minusDays(20));
        // 承诺 -5 付 100，但 -6 就收清了 → 已兑现，且今天未结 0
        collectionLogService.create(req(ar, TODAY.minusDays(10), "PHONE", TODAY.minusDays(5), new BigDecimal("100")));
        receive(ar, "100", TODAY.minusDays(6));

        CollectionFollowUpResult r = collectionLogService.followUp(7, null, 200);
        assertTrue(r.getRows().stream().noneMatch(x -> ar.getId().equals(x.getReceivableId())),
                "已结清的单不该出现在任何一类");
    }

    @Test
    @DisplayName("T17 当前承诺取最新一条：旧 BROKEN + 新 KEPT → 不再进清单")
    void currentPromiseIsLatest() {
        FinReceivable ar = receivable(CUS_X, "100", TODAY.minusDays(40), TODAY.minusDays(20));
        // 旧承诺：-20 催、-10 承诺付 100，没付 → 它自己是 BROKEN
        collectionLogService.create(req(ar, TODAY.minusDays(20), "PHONE", TODAY.minusDays(10), new BigDecimal("100")));
        // 新承诺：-8 催、-3 承诺付 100，-4 付清 → KEPT
        collectionLogService.create(req(ar, TODAY.minusDays(8), "VISIT", TODAY.minusDays(3), new BigDecimal("100")));
        receive(ar, "100", TODAY.minusDays(4));

        CollectionFollowUpResult r = collectionLogService.followUp(7, null, 200);
        assertTrue(r.getRows().stream().noneMatch(x -> ar.getId().equals(x.getReceivableId())),
                "最新承诺已兑现，不该再因为旧承诺被顶进违约清单");

        List<CollectionLogView> list = collectionLogService.list(ar.getId(), null);
        assertEquals(2, list.size());
        assertEquals(CollectionLogView.PROMISE_KEPT, list.get(0).getPromiseStatus(), "最新一条（-8）已兑现");
        assertEquals(CollectionLogView.PROMISE_BROKEN, list.get(1).getPromiseStatus(), "旧承诺（-20）自己仍是违约");
    }

    @Test
    @DisplayName("T18 清单的未结额用今天的值（不做时点重放），逾期未催的单 outstanding 正确")
    void followUpUsesTodayOutstanding() {
        FinReceivable ar = receivable(CUS_Y, "500", TODAY.minusDays(60), TODAY.minusDays(40));
        receive(ar, "200", TODAY.minusDays(30));   // 部分收款

        CollectionFollowUpResult r = collectionLogService.followUp(7, null, 200);
        CollectionFollowUpRow row = r.getRows().stream()
                .filter(x -> ar.getId().equals(x.getReceivableId())).findFirst().orElseThrow();
        assertEquals("NEVER", row.getKind());
        assertEquals(0, new BigDecimal("300").compareTo(row.getOutstanding()), "未结额 = 500 − 200");
    }

    @Test
    @DisplayName("T19 台账列表回填与历史明细同口径：promiseDays 必须一起给（真机曾漏，列表只显示「今天到期」）")
    void listBackfillCarriesPromiseDays() {
        FinReceivable ar = receivable(CUS_Y, "100", TODAY.minusDays(30), TODAY.minusDays(1));
        collectionLogService.create(req(ar, TODAY, "PHONE", TODAY.plusDays(3), new BigDecimal("60")));

        FinReceivable row = arapService.receivables(1, 200, CUS_Y, null, null).getRecords().stream()
                .filter(x -> ar.getId().equals(x.getId())).findFirst().orElseThrow();

        assertEquals(CollectionLogView.PROMISE_PENDING, row.getPromiseStatus());
        assertEquals(3, row.getPromiseDays(), "台账「催收」列要靠它显示「剩 3 天」");
        assertEquals(1, row.getCollectCount());
        assertEquals(TODAY, row.getLastCollectDate());
        // 与历史明细必须是同一个数：两个出口两个算法，迟早对不上（坑 58）
        CollectionLogView v = collectionLogService.list(ar.getId(), null).get(0);
        assertEquals(v.getPromiseDays(), row.getPromiseDays());
    }

    @Test
    @DisplayName("T20 违约单的列表回填 promiseDays 为「已超几天」，无承诺单为 null")
    void listBackfillBrokenAndNone() {
        FinReceivable broken = receivable(CUS_Y, "100", TODAY.minusDays(40), TODAY.minusDays(30));
        collectionLogService.create(req(broken, TODAY.minusDays(10), "PHONE", TODAY.minusDays(5), new BigDecimal("50")));
        FinReceivable plain = receivable(CUS_Z, "100", TODAY.minusDays(40), TODAY.minusDays(30));
        collectionLogService.create(req(plain, TODAY.minusDays(3), "PHONE", null, null));

        List<FinReceivable> rows = arapService.receivables(1, 200, null, null, null).getRecords();
        FinReceivable b = rows.stream().filter(x -> broken.getId().equals(x.getId())).findFirst().orElseThrow();
        FinReceivable p = rows.stream().filter(x -> plain.getId().equals(x.getId())).findFirst().orElseThrow();

        assertEquals(CollectionLogView.PROMISE_BROKEN, b.getPromiseStatus());
        assertEquals(5, b.getPromiseDays(), "承诺日 -5，今天 -(-5) = 超 5 天");
        assertEquals(CollectionLogView.PROMISE_NONE, p.getPromiseStatus());
        assertNull(p.getPromiseDays(), "没承诺就没有天数，不能填 0（0 表示今天到期）");
    }

    // ------------------------------------------------------------ 造数

    private void seedCustomer(Long id, String code, String name) {
        BaseCustomer c = new BaseCustomer();
        c.setId(id);
        c.setCode(code);
        c.setName(name);
        c.setStatus("ENABLED");
        c.setDeleted(false);
        c.setCreditDays(30);
        customerMapper.insert(c);
    }

    private FinReceivable receivable(Long customerId, String amount, LocalDate bizDate, LocalDate dueDate) {
        ArapCreateRequest req = new ArapCreateRequest();
        req.setPartnerId(customerId);
        req.setBizType("SALES_DELIVERY");
        req.setBizId(BIZ_ID.incrementAndGet());
        req.setBizNo("SD-COLL-" + DOC_SEQ.incrementAndGet());
        req.setAmount(new BigDecimal(amount));
        req.setBizDate(bizDate);
        req.setDueDate(dueDate);
        return arapService.ensureReceivable(req);
    }

    /** 直接插核销流水（本模块只看日期/金额/作废日，不关心记账），并同步应收的已收与状态 */
    private FinSettlement receive(FinReceivable ar, String amount, LocalDate date) {
        FinSettlement s = new FinSettlement();
        s.setSettleType("RECEIVE");
        s.setTargetId(ar.getId());
        s.setAmount(new BigDecimal(amount));
        s.setSettleDate(date);
        s.setMethod("BANK");
        s.setStatus(FinSettlement.STATUS_NORMAL);
        settlementMapper.insert(s);
        syncSettled(ar);
        return s;
    }

    /** fin_receivable.settled_amount / status 跟着核销走，否则「已结清」用例测的其实是未结分支 */
    private void syncSettled(FinReceivable ar) {
        BigDecimal settled = jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM fin_settlement "
                        + "WHERE target_id = ? AND settle_type = 'RECEIVE' AND status <> 'REVERSED'",
                BigDecimal.class, ar.getId());
        String status = settled.compareTo(ar.getAmount()) >= 0 ? "SETTLED"
                : settled.signum() > 0 ? "PARTIAL" : "OPEN";
        jdbc.update("UPDATE fin_receivable SET settled_amount = ?, status = ? WHERE id = ?",
                settled, status, ar.getId());
        ar.setSettledAmount(settled);
        ar.setStatus(status);
    }

    private CollectionLogRequest req(FinReceivable ar, LocalDate collectDate, String method,
                                     LocalDate promiseDate, BigDecimal promiseAmount) {
        CollectionLogRequest req = new CollectionLogRequest();
        req.setReceivableId(ar.getId());
        req.setCollectDate(collectDate);
        req.setMethod(method);
        req.setContact("李会计");
        req.setContent("电话沟通，客户说资金紧张");
        req.setPromiseDate(promiseDate);
        req.setPromiseAmount(promiseAmount);
        return req;
    }
}
