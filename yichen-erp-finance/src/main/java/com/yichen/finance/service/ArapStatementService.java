package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerProfile;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ArapStatementView;
import com.yichen.finance.dto.StatementLineView;
import com.yichen.finance.dto.StatementOpenItemView;
import com.yichen.finance.entity.FinArapAdjust;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinArapAdjustMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import com.yichen.finance.support.AgeBucket;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 往来对账单（M83）：一个往来单位、一段期间，输出可自证的三段式账单。
 *
 * <p>口径见 {@code docs/arap-statement-design.md}。核心是一条恒等式与一套时点重放：</p>
 * <pre>
 *   期末余额 = 期初余额 + 本期增加 − 本期减少
 *   本期增加 = 本期单据发生（BIZ） + 本期核销作废（REVERSE）
 *   本期减少 = 本期冲减（ADJUST） + 本期核销（SETTLE）
 * </pre>
 *
 * <p>八条最容易改坏的，写在类注释里（改之前先读）：</p>
 * <ol>
 *   <li><b>期初不是今天的值</b>：{@code amountAt(t) = 当前 amount + 该日之后发生的冲减}。
 *       {@code fin_receivable.amount} 被退货原地改小过，不倒推就会「客户退了一次货，历史期初也跟着变小」。</li>
 *   <li><b>已核销必须按结算流水重放</b>，不能读 {@code settled_amount}（那是当前值，坑 63）。</li>
 *   <li><b>核销作废是独立一行 REVERSE</b>：「9 月收款、11 月作废」的客户查 11 月账单，
 *       期初已经扣过这笔、本期必须加回来，否则 {@code diff ≠ 0}。</li>
 *   <li><b>两条过滤不能写松</b>：{@code SETTLE} 要「未作废 或 作废日 &gt; to」，
 *       {@code REVERSE} 要「作废日 ∈ 期间 且 settle_date &lt; from」——写松了「本期收本期作废」会双记。</li>
 *   <li><b>BIZ 行金额取「原始开单金额」</b>（当前 amount + 该单全部分次冲减），
 *       不是「业务日当天的余额」：发生额是「当初开了多少钱」，每次冲减另出一行 ADJUST。
 *       拿当天余额当发生额会让「开单当天就退货」的单少算一笔（净额丢了冲减那一行）。</li>
 *   <li><b>只统计「还存在的单据」的流水</b>：原单被逻辑删除后，指向它的核销与冲减也一并不出现，
 *       否则借方少了一行、贷方还留着，{@code diff} 立刻不为 0。</li>
 *   <li><b>{@code diff} 不抹平</b>：它就是本报表的自证信号（坑 73 同原则），页面必须显示。</li>
 *   <li><b>截断只影响展示</b>：明细/未结超上限被截断时，合计与期末仍按全量算（D12）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class ArapStatementService {

    /** 明细行上限：超过就截断并标记 {@code truncated}（一页一百多行，三千行已是几年的量） */
    public static final int LINE_LIMIT = 3000;
    /** 未结清单上限 */
    public static final int OPEN_LIMIT = 2000;
    /** 期间跨度上限（天）：一年，含闰年 */
    private static final int MAX_SPAN_DAYS = 366;
    /** 往来单位下拉最多返回条数 */
    private static final int PARTNER_LIMIT = 50;

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    /** 同日事件呈现顺序：先有单据、再冲减、再收款、最后作废回加（设计 D5） */
    private static final List<String> KIND_ORDER = List.of(
            StatementLineView.KIND_BIZ, StatementLineView.KIND_ADJUST,
            StatementLineView.KIND_SETTLE, StatementLineView.KIND_REVERSE);

    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinSettlementMapper settlementMapper;
    private final FinArapAdjustMapper adjustMapper;

    /**
     * 往来单位查询。base 模块提供实现，finance 不依赖 base。
     * <p>多实现时不能 {@code getIfAvailable()}（坑 53），这里 {@code orderedStream()} 取第一个。
     */
    private final ObjectProvider<PartnerDirectory> directoryProvider;

    // ------------------------------------------------------------------ 对账单

    @Transactional(readOnly = true)
    public ArapStatementView statement(String type, Long partnerId, LocalDate from, LocalDate to) {
        String t = normalizeType(type);
        if (partnerId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定往来单位");
        }
        LocalDate start = requireDate(from, "请指定对账期间（起止日期必填）");
        LocalDate end = requireDate(to, "请指定对账期间（起止日期必填）");
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "起始日期不能晚于截止日期");
        }
        if (end.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "截止日不能晚于今天");
        }
        if (ChronoUnit.DAYS.between(start, end) > MAX_SPAN_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账期间不能超过一年");
        }

        boolean receivable = ArapStatementView.TYPE_RECEIVABLE.equals(t);
        PartnerProfile partner = requirePartner(t, partnerId);

        // 1) 全量取数（不限日期）：期初要 from 之前的单，倒推要 to 之后的冲减
        List<DocRow> docs = loadDocs(receivable, partnerId);
        Map<Long, DocRow> docById = new LinkedHashMap<>();
        for (DocRow d : docs) docById.put(d.id(), d);

        Map<Long, List<FinArapAdjust>> adjustsByTarget = loadAdjusts(t, partnerId, docById.keySet());
        Map<Long, List<FinSettlement>> settlesByTarget = loadSettles(receivable, docById.keySet());

        // 2) 期初 / 期末：两个时点各算一次，中间必须由本期四类事件解释
        BigDecimal beginBalance = balanceAt(docs, adjustsByTarget, settlesByTarget, start.minusDays(1));
        BigDecimal endByPoint = balanceAt(docs, adjustsByTarget, settlesByTarget, end);

        // 3) 四类事件合成时间线
        List<Line> raw = new ArrayList<>();
        for (DocRow d : docs) {
            if (d.bizDate() == null) continue;
            if (d.bizDate().isBefore(start) || d.bizDate().isAfter(end)) continue;
            // BIZ 行的金额 = 该单的**原始开单金额**（当前 amount + 它全部分次冲减），
            // 而不是「业务日当天的余额」：发生额永远是「当初开了多少钱」，
            // 之后每一次冲减都由独立的 ADJUST 行承接，跨期与同期退货因此都自洽。
            BigDecimal bizAmount = originalAmount(d, adjustsByTarget);
            Line l = new Line();
            l.date = d.bizDate();
            l.kind = StatementLineView.KIND_BIZ;
            l.bizType = d.bizType();
            l.docNo = d.docNo();
            l.bizNo = d.bizNo();
            l.dueDate = d.dueDate();
            l.remark = d.remark();
            l.seqId = d.id();
            setAmount(l, bizAmount, false);
            raw.add(l);
        }
        for (Map.Entry<Long, List<FinArapAdjust>> e : adjustsByTarget.entrySet()) {
            DocRow d = docById.get(e.getKey());
            for (FinArapAdjust a : e.getValue()) {
                if (a.getAdjustDate() == null) continue;
                if (a.getAdjustDate().isBefore(start) || a.getAdjustDate().isAfter(end)) continue;
                Line l = new Line();
                l.date = a.getAdjustDate();
                l.kind = StatementLineView.KIND_ADJUST;
                l.bizType = a.getBizType();
                l.docNo = d == null ? null : d.docNo();
                l.bizNo = a.getBizNo();
                l.remark = a.getRemark();
                l.seqId = a.getId();
                setAmount(l, nz(a.getAmount()), true);
                raw.add(l);
            }
        }
        for (Map.Entry<Long, List<FinSettlement>> e : settlesByTarget.entrySet()) {
            DocRow d = docById.get(e.getKey());
            for (FinSettlement s : e.getValue()) {
                BigDecimal amount = nz(s.getAmount());
                LocalDate rev = reverseDate(s);
                boolean reversed = FinSettlement.STATUS_REVERSED.equals(s.getStatus());
                // SETTLE：本期真实收到的款（当时没被作废）
                if (s.getSettleDate() != null
                        && !s.getSettleDate().isBefore(start) && !s.getSettleDate().isAfter(end)
                        && (!reversed || (rev != null && rev.isAfter(end)))) {
                    Line l = new Line();
                    l.date = s.getSettleDate();
                    l.kind = StatementLineView.KIND_SETTLE;
                    l.bizType = receivable ? ArapService.BIZ_TYPE_RECEIPT : ArapService.BIZ_TYPE_PAYMENT;
                    l.docNo = d == null ? null : d.docNo();
                    l.bizNo = d == null ? null : d.bizNo();
                    l.method = s.getMethod();
                    l.seqId = s.getId();
                    setAmount(l, amount, true);
                    raw.add(l);
                }
                // REVERSE：本期作废的、上期就已入账的核销（把上期扣掉的加回来）
                if (rev != null && !rev.isBefore(start) && !rev.isAfter(end)
                        && s.getSettleDate() != null && s.getSettleDate().isBefore(start)) {
                    Line l = new Line();
                    l.date = rev;
                    l.kind = StatementLineView.KIND_REVERSE;
                    l.bizType = ArapService.BIZ_TYPE_SETTLE_REVERSAL;
                    l.docNo = d == null ? null : d.docNo();
                    l.bizNo = d == null ? null : d.bizNo();
                    l.remark = "作废 " + (s.getSettleDate() == null ? "" : s.getSettleDate().toString()) + " 的核销";
                    l.seqId = s.getId();
                    setAmount(l, amount, false);
                    raw.add(l);
                }
            }
        }

        // 4) 排序 + 滚动余额
        raw.sort(Comparator.comparing((Line l) -> l.date == null ? LocalDate.MIN : l.date)
                .thenComparingInt(l -> KIND_ORDER.indexOf(l.kind))
                .thenComparing(l -> l.seqId == null ? 0L : l.seqId));

        BigDecimal balance = beginBalance;
        int seq = 0;
        List<StatementLineView> lines = new ArrayList<>();
        BigDecimal increaseTotal = ZERO;
        BigDecimal increaseBiz = ZERO;
        BigDecimal increaseReverse = ZERO;
        BigDecimal decreaseAdjust = ZERO;
        BigDecimal decreaseSettle = ZERO;
        boolean truncated = false;
        for (Line l : raw) {
            if (l.increase) {
                increaseTotal = increaseTotal.add(l.amount);
                if (StatementLineView.KIND_BIZ.equals(l.kind)) increaseBiz = increaseBiz.add(l.amount);
                else increaseReverse = increaseReverse.add(l.amount);
                balance = balance.add(l.amount);
            } else {
                if (StatementLineView.KIND_ADJUST.equals(l.kind)) decreaseAdjust = decreaseAdjust.add(l.amount);
                else decreaseSettle = decreaseSettle.add(l.amount);
                balance = balance.subtract(l.amount);
            }
            if (lines.size() < LINE_LIMIT) {
                seq++;
                StatementLineView v = new StatementLineView();
                v.setSeq(seq);
                v.setDate(l.date);
                v.setKind(l.kind);
                v.setBizType(l.bizType);
                v.setBizTypeName(bizTypeName(l.bizType));
                v.setDocNo(l.docNo);
                v.setBizNo(l.bizNo);
                v.setDueDate(l.dueDate);
                if (l.increase == receivable) {
                    v.setDebit(l.amount);
                    v.setCredit(ZERO);
                } else {
                    v.setDebit(ZERO);
                    v.setCredit(l.amount);
                }
                v.setBalance(balance);
                v.setRemark(l.remark);
                v.setMethod(l.method);
                lines.add(v);
            } else {
                truncated = true;
            }
        }

        // 5) 期末未结清单 + 汇总
        List<StatementOpenItemView> openItems = new ArrayList<>();
        BigDecimal openTotal = ZERO;
        BigDecimal overdueAmount = ZERO;
        int overdueCount = 0;
        int oldestOverdue = 0;
        Map<String, BigDecimal> bucketAmount = new LinkedHashMap<>();
        boolean openTruncated = false;
        for (DocRow d : docs) {
            BigDecimal outstanding = openAt(d, end, adjustsByTarget, settlesByTarget);
            if (outstanding.signum() <= 0 || d.bizDate() == null || d.bizDate().isAfter(end)) continue;
            openTotal = openTotal.add(outstanding);
            int overdue = overdueDays(d.dueDate(), end);
            String bucket = AgeBucket.bucketOf(ageDays(d.bizDate(), end));
            bucketAmount.merge(bucket, outstanding, BigDecimal::add);
            if (overdue > 0) {
                overdueAmount = overdueAmount.add(outstanding);
                overdueCount++;
                oldestOverdue = Math.max(oldestOverdue, overdue);
            }
            if (openItems.size() < OPEN_LIMIT) {
                StatementOpenItemView item = new StatementOpenItemView();
                item.setDocNo(d.docNo());
                item.setBizType(d.bizType());
                item.setBizTypeName(bizTypeName(d.bizType()));
                item.setBizNo(d.bizNo());
                item.setBizDate(d.bizDate());
                item.setDueDate(d.dueDate());
                item.setAmount(amountAt(d, end, adjustsByTarget));
                item.setSettled(item.getAmount().subtract(outstanding));
                item.setOutstanding(outstanding);
                item.setOverdueDays(overdue);
                item.setBucket(bucket);
                openItems.add(item);
            } else {
                openTruncated = true;
            }
        }
        openItems.sort(Comparator.comparing(StatementOpenItemView::getBizDate,
                Comparator.nullsLast(Comparator.naturalOrder())));

        // 6) 恒等式与自证
        BigDecimal endBalance = beginBalance.add(increaseTotal).subtract(decreaseAdjust).subtract(decreaseSettle);
        BigDecimal diff = endBalance.subtract(endByPoint);

        ArapStatementView view = new ArapStatementView();
        view.setType(t);
        view.setPartner(partner);
        view.setFrom(start);
        view.setTo(end);
        view.setGeneratedAt(LocalDateTime.now());
        view.setBeginBalance(beginBalance);
        view.setIncreaseSide(receivable ? ArapStatementView.SIDE_DEBIT : ArapStatementView.SIDE_CREDIT);
        view.setPeriodIncrease(increaseTotal);
        view.setPeriodIncreaseBiz(increaseBiz);
        view.setPeriodIncreaseReverse(increaseReverse);
        view.setPeriodDecrease(decreaseAdjust.add(decreaseSettle));
        view.setPeriodDecreaseAdjust(decreaseAdjust);
        view.setPeriodDecreaseSettle(decreaseSettle);
        view.setEndBalance(endBalance);
        view.setDiff(diff);
        view.setLines(lines);
        view.setOpenItems(openItems);
        view.setOpenTotal(openTotal);
        view.setOverdueAmount(overdueAmount);
        view.setOverdueCount(overdueCount);
        view.setOldestOverdueDays(oldestOverdue);
        view.setMaxBucket(maxBucket(bucketAmount, openTotal));
        view.setTruncated(truncated || openTruncated);
        view.setApproximateAdjust(hasUnrecordedAdjust(docs, adjustsByTarget));
        return view;
    }

    // ------------------------------------------------------------------ 往来单位下拉

    /**
     * 往来单位远程搜索（≤50 条）。关键字为空时返回空列表——几万客户全量拉进下拉没有意义，
     * 前端必须是「输入编码或名称再搜」的远程模式。
     */
    @Transactional(readOnly = true)
    public List<PartnerRef> partners(String type, String keyword) {
        String t = normalizeType(type);
        if (!StringUtils.hasText(keyword)) return List.of();
        PartnerDirectory dir = requireDirectory();
        List<Long> ids = dir.search(partnerType(t), keyword.trim(), PARTNER_LIMIT);
        if (ids.isEmpty()) return List.of();
        Map<Long, PartnerRef> refs = dir.load(partnerType(t), ids);
        List<PartnerRef> out = new ArrayList<>();
        for (Long id : ids) {
            PartnerRef ref = refs.get(id);
            if (ref != null) out.add(ref);
        }
        return out;
    }

    // ------------------------------------------------------------------ 时点计算

    /**
     * 某时点余额 = Σ 该时点已生效单据的（当时金额 − 当时已核销）。
     *
     * <p>这是本报表的地基：期初与期末都调它，而明细行由四类事件累加得到——
     * 两条独立路径算出的期末必须相等，{@code diff} 才有诊断价值（设计 D3）。</p>
     */
    private BigDecimal balanceAt(List<DocRow> docs, Map<Long, List<FinArapAdjust>> adjusts,
                                 Map<Long, List<FinSettlement>> settles, LocalDate t) {
        BigDecimal sum = ZERO;
        for (DocRow d : docs) {
            sum = sum.add(openAt(d, t, adjusts, settles));
        }
        return sum;
    }

    /** 单据在 t 时点的未结：单据还没发生（bizDate &gt; t）时为 0 */
    private BigDecimal openAt(DocRow d, LocalDate t, Map<Long, List<FinArapAdjust>> adjusts,
                              Map<Long, List<FinSettlement>> settles) {
        if (d.bizDate() == null || d.bizDate().isAfter(t)) return ZERO;
        return amountAt(d, t, adjusts).subtract(settledAt(d.id(), t, settles));
    }

    /**
     * 单据的<b>原始开单金额</b>：当前 amount + 它全部分次冲减。
     *
     * <p>用于 BIZ 行与「原金额」列。不要拿它当时点值——它回答「当初开了多少钱」，
     * 而 {@link #amountAt} 回答「某个日期那天账上是多少钱」，两者只在没有后续冲减时相等。</p>
     */
    private BigDecimal originalAmount(DocRow d, Map<Long, List<FinArapAdjust>> adjusts) {
        BigDecimal amount = d.amount();
        for (FinArapAdjust a : adjusts.getOrDefault(d.id(), List.of())) {
            amount = amount.add(nz(a.getAmount()));
        }
        return amount;
    }

    /**
     * 单据在 t 时点的「当时金额」：当前 amount + t 之后发生的冲减（倒推）。
     * <p>严格大于 t 才算「t 之后」——t 当天的冲减在 t 时点已经发生，不该被加回来。
     */
    private BigDecimal amountAt(DocRow d, LocalDate t, Map<Long, List<FinArapAdjust>> adjusts) {
        BigDecimal amount = d.amount();
        for (FinArapAdjust a : adjusts.getOrDefault(d.id(), List.of())) {
            if (a.getAdjustDate() != null && a.getAdjustDate().isAfter(t)) {
                amount = amount.add(nz(a.getAmount()));
            }
        }
        return amount;
    }

    /**
     * 单据在 t 时点的已核销：{@code settle_date <= t} 且「未作废 或 作废日 &gt; t」。
     * <p>作废日缺失时回退 {@code updated_time}（V58 已回填过，双保险）。
     */
    private BigDecimal settledAt(Long docId, LocalDate t, Map<Long, List<FinSettlement>> settles) {
        BigDecimal sum = ZERO;
        for (FinSettlement s : settles.getOrDefault(docId, List.of())) {
            if (s.getSettleDate() == null || s.getSettleDate().isAfter(t)) continue;
            LocalDate rev = reverseDate(s);
            if (FinSettlement.STATUS_REVERSED.equals(s.getStatus()) && (rev == null || !rev.isAfter(t))) continue;
            sum = sum.add(nz(s.getAmount()));
        }
        return sum;
    }

    // ------------------------------------------------------------------ 取数

    private List<DocRow> loadDocs(boolean receivable, Long partnerId) {
        List<DocRow> out = new ArrayList<>();
        if (receivable) {
            for (FinReceivable ar : receivableMapper.selectList(new LambdaQueryWrapper<FinReceivable>()
                    .eq(FinReceivable::getCustomerId, partnerId))) {
                out.add(new DocRow(ar.getId(), ar.getDocNo(), ar.getBizType(), ar.getBizNo(),
                        fallbackDate(ar.getBizDate(), ar.getCreatedTime()), ar.getDueDate(),
                        nz(ar.getAmount()), ar.getRemark()));
            }
        } else {
            for (FinPayable ap : payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                    .eq(FinPayable::getSupplierId, partnerId))) {
                out.add(new DocRow(ap.getId(), ap.getDocNo(), ap.getBizType(), ap.getBizNo(),
                        fallbackDate(ap.getBizDate(), ap.getCreatedTime()), ap.getDueDate(),
                        nz(ap.getAmount()), ap.getRemark()));
            }
        }
        return out;
    }

    /**
     * 该往来单位的冲减流水，按被冲单据归集。
     * <p>过滤 {@code targetId ∈ 现存单据}：原单被逻辑删除后，它的冲减也不该再出现在任何一行里
     * （否则借方少一行、贷方还留着，{@code diff} 立刻不为 0，见类注释⑥）。
     */
    private Map<Long, List<FinArapAdjust>> loadAdjusts(String type, Long partnerId,
                                                       java.util.Set<Long> docIds) {
        Map<Long, List<FinArapAdjust>> map = new HashMap<>();
        if (docIds.isEmpty()) return map;
        for (FinArapAdjust a : adjustMapper.selectList(new LambdaQueryWrapper<FinArapAdjust>()
                .eq(FinArapAdjust::getArapType, type)
                .in(FinArapAdjust::getTargetId, docIds))) {
            map.computeIfAbsent(a.getTargetId(), k -> new ArrayList<>()).add(a);
        }
        return map;
    }

    /**
     * 该往来单位单据上的全部核销流水（含已作废），按被核销单据归集。
     * <p>不过滤作废：作废本身就是要单独呈现的事件（REVERSE），由使用者自己判断时点。
     */
    private Map<Long, List<FinSettlement>> loadSettles(boolean receivable, java.util.Set<Long> docIds) {
        Map<Long, List<FinSettlement>> map = new HashMap<>();
        if (docIds.isEmpty()) return map;
        for (FinSettlement s : settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, receivable ? "RECEIVE" : "PAY")
                .in(FinSettlement::getTargetId, docIds))) {
            map.computeIfAbsent(s.getTargetId(), k -> new ArrayList<>()).add(s);
        }
        return map;
    }

    // ------------------------------------------------------------------ 辅助

    /**
     * 是否存在「没留痕的冲减」（设计 D2）：remark 里写了「冲减」、但该单没有任何
     * {@code fin_arap_adjust} 行。这只能说明「本期发生额是净额口径、少了一行明细」，不影响任何金额。
     */
    private static boolean hasUnrecordedAdjust(List<DocRow> docs, Map<Long, List<FinArapAdjust>> adjusts) {
        for (DocRow d : docs) {
            if (d.remark() != null && d.remark().contains("冲减")
                    && adjusts.getOrDefault(d.id(), List.of()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static String maxBucket(Map<String, BigDecimal> bucketAmount, BigDecimal openTotal) {
        if (openTotal.signum() <= 0 || bucketAmount.isEmpty()) return null;
        String best = null;
        BigDecimal max = ZERO;
        for (Map.Entry<String, BigDecimal> e : bucketAmount.entrySet()) {
            if (e.getValue().compareTo(max) > 0) {
                max = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    private static int overdueDays(LocalDate dueDate, LocalDate asOf) {
        if (dueDate == null) return 0;
        long days = ChronoUnit.DAYS.between(dueDate, asOf);
        return days < 0 ? 0 : (int) days;
    }

    private static int ageDays(LocalDate bizDate, LocalDate asOf) {
        if (bizDate == null) return 0;
        long days = ChronoUnit.DAYS.between(bizDate, asOf);
        return days < 0 ? 0 : (int) days;
    }

    private static String bizTypeName(String code) {
        return VoucherBizType.labelOf(code);
    }

    /**
     * 给时间线一行记金额与方向。
     *
     * @param isDecrease 这一行是否让余额变小（冲减、核销为 true；单据发生、作废回加为 false）
     */
    private static void setAmount(Line l, BigDecimal amount, boolean isDecrease) {
        l.amount = amount;
        l.increase = !isDecrease;
    }

    private static LocalDate reverseDate(FinSettlement s) {
        if (s.getReversedDate() != null) return s.getReversedDate();
        return s.getUpdatedTime() != null ? s.getUpdatedTime().toLocalDate() : null;
    }

    private static LocalDate fallbackDate(LocalDate bizDate, LocalDateTime createdTime) {
        if (bizDate != null) return bizDate;
        return createdTime != null ? createdTime.toLocalDate() : null;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }

    private static LocalDate requireDate(LocalDate d, String message) {
        if (d == null) throw new BusinessException(ErrorCode.PARAM_ERROR, message);
        return d;
    }

    private static String normalizeType(String type) {
        if (!StringUtils.hasText(type)) return ArapStatementView.TYPE_RECEIVABLE;
        String t = type.trim().toUpperCase();
        if (!ArapStatementView.TYPE_RECEIVABLE.equals(t) && !ArapStatementView.TYPE_PAYABLE.equals(t)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账类型只支持 RECEIVABLE / PAYABLE");
        }
        return t;
    }

    private static String partnerType(String type) {
        return ArapStatementView.TYPE_RECEIVABLE.equals(type)
                ? PartnerDirectory.TYPE_CUSTOMER : PartnerDirectory.TYPE_SUPPLIER;
    }

    /**
     * 取往来单位抬头：主数据查不到就 {@code 10004}（一份账单不能对应一个不存在的对象，D8）；
     * 但「实现不支持 profile」不算查不到——此时降级为只有编码与名称，账单照样能出（D9）。
     */
    private PartnerProfile requirePartner(String type, Long partnerId) {
        PartnerDirectory dir = requireDirectory();
        PartnerProfile profile = dir.profile(partnerType(type), partnerId);
        if (profile != null) return profile;
        PartnerRef ref = dir.load(partnerType(type), List.of(partnerId)).get(partnerId);
        if (ref == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "往来单位不存在或已删除");
        }
        return new PartnerProfile(ref.id(), ref.code(), ref.name(), null, null, null, null, ref.creditDays());
    }

    private PartnerDirectory requireDirectory() {
        return directoryProvider.orderedStream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SYSTEM_ERROR, "往来单位查询组件不可用，无法生成对账单"));
    }

    /** 一张往来单据（应收/应付）在读侧的样子：已把 biz_date 回退成非空 */
    private record DocRow(Long id, String docNo, String bizType, String bizNo, LocalDate bizDate,
                          LocalDate dueDate, BigDecimal amount, String remark) {
    }

    /** 时间线上的一行（内部结构，不对外）：{@code increase} = 这一行让余额变大 */
    private static final class Line {
        private LocalDate date;
        private String kind;
        private String bizType;
        private String docNo;
        private String bizNo;
        private LocalDate dueDate;
        private BigDecimal amount = ZERO;
        private boolean increase;
        private String remark;
        private String method;
        private Long seqId;
    }
}
