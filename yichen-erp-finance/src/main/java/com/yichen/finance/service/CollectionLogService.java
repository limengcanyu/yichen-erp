package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.common.spi.UserDisplayPort;
import com.yichen.finance.dto.CollectionFollowUpResult;
import com.yichen.finance.dto.CollectionFollowUpRow;
import com.yichen.finance.dto.CollectionLogRequest;
import com.yichen.finance.dto.CollectionLogView;
import com.yichen.finance.dto.CollectionUpdateRequest;
import com.yichen.finance.entity.CollectionMethod;
import com.yichen.finance.entity.FinCollectionLog;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinCollectionLogMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 催收记录与承诺还款（M85）。口径见 {@code docs/collection-log-design.md}。
 *
 * <p>六条最容易被改坏的：
 * <ol>
 *   <li><b>承诺状态不落库</b>（D2）：{@code PENDING/KEPT/BROKEN} 每次读的时候按
 *       {@code fin_settlement} 重放算。这样核销作废后状态能自己退回去；落库做不到。
 *       「已收」的口径是「截至某日且未被作废」，<b>不看作废日期</b>——
 *       与账龄表的时点重放刻意不同，见 {@link #paid} 的注释。</li>
 *   <li><b>基线要减</b>：{@code fulfilled = paid(promiseDate) − paid(collectDate) ≥ promiseAmount}。
 *       不减基线会把「催收前已收 40、承诺 60、之后只收 30」错判成已兑现。</li>
 *   <li><b>先判兑现、再判日期</b>：承诺日当天付清必须立刻是 KEPT；当天还没付不算违约
 *       （只有 {@code today > promiseDate} 才 BROKEN）。</li>
 *   <li><b>「当前承诺」= 最新一条带承诺的记录</b>：不取最新会把已经补付过的旧承诺反复顶进违约清单。</li>
 *   <li><b>承诺上限与「能不能催」按 {@code collectDate} 时点算</b>，不按今天——支持结清后补录历史催收（D3/D5）。</li>
 *   <li><b>待跟进清单的未结额用今天的值</b>，与账龄表的时点重放刻意相反（§6.3）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class CollectionLogService {

    public static final String KIND_BROKEN = "BROKEN";
    public static final String KIND_DUE_SOON = "DUE_SOON";
    public static final String KIND_NEVER = "NEVER";

    /** 承诺日最远：超过一年还不知道付不付的「承诺」是坏账苗头，不是承诺 */
    private static final int PROMISE_MAX_DAYS = 365;
    private static final int DUE_SOON_DEFAULT = 7;
    private static final int DUE_SOON_MAX = 30;
    private static final int FOLLOW_UP_DEFAULT_LIMIT = 200;
    private static final int FOLLOW_UP_MAX_LIMIT = 500;
    /** 复用账龄表的写法：关键字最多解析的客户 id 数 */
    private static final int KEYWORD_LIMIT = 500;
    /** IN 分片（与 M29/M40/M50 一致） */
    private static final int IN_CHUNK = 500;
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private static final int CONTENT_MAX = 500;
    private static final int CONTACT_MAX = 64;

    /** 同一张单内：日期倒序、同日按录入倒序。第一条即「最近一次」 */
    private static final Comparator<FinCollectionLog> LOG_DESC = Comparator
            .comparing(FinCollectionLog::getCollectDate, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(FinCollectionLog::getCreatedTime, Comparator.nullsLast(Comparator.reverseOrder()));

    private final FinCollectionLogMapper logMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinSettlementMapper settlementMapper;
    private final ObjectProvider<PartnerDirectory> directoryProvider;
    private final ObjectProvider<UserDisplayPort> userPortProvider;

    // ------------------------------------------------------------------ 查询

    /**
     * 催收历史。参数二选一：{@code receivableId}（单据抽屉）或 {@code customerId}（客户维度）。
     * <p>都不传返回空列表而不是全库：这个接口没有「看所有催收」的用法，返回全库只会被误用。
     */
    @Transactional(readOnly = true)
    public List<CollectionLogView> list(Long receivableId, Long customerId) {
        if (receivableId == null && customerId == null) return List.of();

        LambdaQueryWrapper<FinCollectionLog> w = new LambdaQueryWrapper<>();
        if (receivableId != null) w.eq(FinCollectionLog::getReceivableId, receivableId);
        if (customerId != null) w.eq(FinCollectionLog::getCustomerId, customerId);
        w.orderByDesc(FinCollectionLog::getCollectDate).orderByDesc(FinCollectionLog::getCreatedTime);
        List<FinCollectionLog> logs = logMapper.selectList(w);
        if (logs.isEmpty()) return List.of();

        Set<Long> receivableIds = new LinkedHashSet<>();
        for (FinCollectionLog l : logs) receivableIds.add(l.getReceivableId());
        return toViews(logs, loadReceivables(receivableIds), loadSettlements(receivableIds));
    }

    // ------------------------------------------------------------------ 新增

    @Transactional
    public CollectionLogView create(CollectionLogRequest req) {
        if (req == null || req.getReceivableId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要催收的应收单");
        }
        if (req.getCollectDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请填写催收日期");
        }
        CollectionMethod method = CollectionMethod.of(req.getMethod());
        if (method == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "催收方式不正确");
        }

        FinReceivable ar = receivableMapper.selectById(req.getReceivableId());
        if (ar == null) throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在");

        LocalDate collectDate = req.getCollectDate();
        LocalDate today = LocalDate.now();

        // 上限与「能不能催」都按 collectDate 时点算，不按今天（D3/D5）：
        // 上周电话催过、这周收清了、今天补录，是完全合法且刚上线时最常见的操作
        Map<Long, List<FinSettlement>> settled = loadSettlements(List.of(ar.getId()));
        BigDecimal outstanding = nz(ar.getAmount()).subtract(paid(settled.get(ar.getId()), collectDate));
        if (outstanding.signum() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该应收在催收日期当天已结清，不需要再催收");
        }

        BigDecimal promiseAmount = req.getPromiseAmount();
        LocalDate promiseDate = req.getPromiseDate();
        if (promiseAmount != null || promiseDate != null) {
            if (promiseAmount == null || promiseDate == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "承诺日期与承诺金额必须同时填写");
            }
            if (promiseAmount.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "承诺金额必须大于 0");
            }
            if (promiseAmount.compareTo(outstanding) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "承诺金额不能超过该单未结金额（¥" + outstanding.setScale(2, RoundingMode.HALF_UP) + "）");
            }
            if (promiseDate.isBefore(collectDate)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "承诺日期不能早于催收日期");
            }
            if (promiseDate.isAfter(today.plusDays(PROMISE_MAX_DAYS))) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "承诺日期不能超过一年");
            }
        }
        assertFollowDate(req.getNextFollowDate(), collectDate);
        assertLength(req.getContact(), CONTACT_MAX, "联系人");
        assertLength(req.getContent(), CONTENT_MAX, "沟通内容");

        FinCollectionLog entity = new FinCollectionLog();
        entity.setReceivableId(ar.getId());
        entity.setCustomerId(ar.getCustomerId());
        entity.setCollectDate(collectDate);
        entity.setMethod(method.name());
        entity.setContact(trimToNull(req.getContact()));
        entity.setContent(trimToNull(req.getContent()));
        entity.setPromiseDate(promiseDate);
        entity.setPromiseAmount(promiseAmount);
        entity.setNextFollowDate(req.getNextFollowDate());
        entity.setStatus(FinCollectionLog.STATUS_NORMAL);
        entity.setRemark(trimToNull(req.getRemark()));
        logMapper.insert(entity);

        return toViews(List.of(entity), Map.of(ar.getId(), ar), settled).get(0);
    }

    // ------------------------------------------------------------------ 修改

    /**
     * 只改四个描述性字段。其它字段传了也忽略——它们是事实，改了会让「上次催收是哪天」
     * 「客户答应过什么」漂移，要调整就新增一条记录（D6）。
     */
    @Transactional
    public CollectionLogView update(Long id, CollectionUpdateRequest req) {
        FinCollectionLog exist = requireLog(id);

        if (req != null) {
            assertLength(req.getContact(), CONTACT_MAX, "联系人");
            assertLength(req.getContent(), CONTENT_MAX, "沟通内容");
            assertFollowDate(req.getNextFollowDate(), exist.getCollectDate());
        }

        // 用 update wrapper 而不是 updateById：这四列都允许清空，updateById 会跳过 null（坑 16）；
        // wrapper 不触发 MetaObjectHandler，updated_time / updated_by 要显式 set（坑 37）
        LambdaUpdateWrapper<FinCollectionLog> w = new LambdaUpdateWrapper<FinCollectionLog>()
                .eq(FinCollectionLog::getId, id)
                .set(FinCollectionLog::getContact, req == null ? null : trimToNull(req.getContact()))
                .set(FinCollectionLog::getContent, req == null ? null : trimToNull(req.getContent()))
                .set(FinCollectionLog::getNextFollowDate, req == null ? null : req.getNextFollowDate())
                .set(FinCollectionLog::getRemark, req == null ? null : trimToNull(req.getRemark()))
                .set(FinCollectionLog::getUpdatedTime, LocalDateTime.now())
                .set(FinCollectionLog::getUpdatedBy, currentUserId());
        int rows = logMapper.update(null, w);
        if (rows == 0) throw new BusinessException(ErrorCode.NOT_FOUND, "催收记录不存在");

        FinCollectionLog fresh = logMapper.selectById(id);
        Set<Long> ids = Set.of(fresh.getReceivableId());
        return toViews(List.of(fresh), loadReceivables(ids), loadSettlements(ids)).get(0);
    }

    // ------------------------------------------------------------------ 删除

    /**
     * 有承诺的记录不能删：承诺是对外承诺过的对象，删除等于让它消失，
     * 而违约清单正是靠它工作的（D6，同 AGENTS 坑 18 的「作废与删除是两个层次」）。
     */
    @Transactional
    public void delete(Long id) {
        FinCollectionLog exist = requireLog(id);
        if (exist.getPromiseAmount() != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该记录包含客户承诺，不能删除（可新增一条记录说明变更）");
        }
        int rows = logMapper.deleteById(id);
        if (rows == 0) throw new BusinessException(ErrorCode.NOT_FOUND, "催收记录不存在");
    }

    // ------------------------------------------------------------------ 待跟进

    /**
     * 待跟进清单（§6.3）。三类都只针对未结应收。
     *
     * <p><b>未结额用今天的值</b>（{@code amount − settled_amount}），不做 asOf 重放：
     * 清单回答「现在还有多少钱没收」，喊人去催的前提是这笔钱现在还欠着。
     * 这与账龄表刻意相反，别「统一」掉——判据是「这个数字要跟外部账对，还是只在页面内自证」（坑 64）。
     */
    @Transactional(readOnly = true)
    public CollectionFollowUpResult followUp(Integer dueSoonDays, String keyword, Integer limit) {
        int soon = dueSoonDays == null ? DUE_SOON_DEFAULT : Math.min(Math.max(dueSoonDays, 1), DUE_SOON_MAX);
        int cap = limit == null ? FOLLOW_UP_DEFAULT_LIMIT : Math.min(Math.max(limit, 1), FOLLOW_UP_MAX_LIMIT);
        LocalDate today = LocalDate.now();

        CollectionFollowUpResult result = new CollectionFollowUpResult();

        List<Long> keywordIds = null;
        if (StringUtils.hasText(keyword)) {
            keywordIds = requireDirectory().search(PartnerDirectory.TYPE_CUSTOMER, keyword.trim(), KEYWORD_LIMIT);
            if (keywordIds.isEmpty()) return result;
        }

        LambdaQueryWrapper<FinReceivable> w = new LambdaQueryWrapper<FinReceivable>()
                .apply("amount - COALESCE(settled_amount, 0) > 0");
        if (keywordIds != null) w.in(FinReceivable::getCustomerId, keywordIds);
        List<FinReceivable> open = receivableMapper.selectList(w);
        if (open.isEmpty()) return result;

        Set<Long> receivableIds = new LinkedHashSet<>();
        for (FinReceivable ar : open) receivableIds.add(ar.getId());

        Map<Long, List<FinCollectionLog>> logsByReceivable = new HashMap<>();
        for (FinCollectionLog l : loadLogs(receivableIds)) {
            logsByReceivable.computeIfAbsent(l.getReceivableId(), k -> new ArrayList<>()).add(l);
        }
        for (List<FinCollectionLog> ls : logsByReceivable.values()) ls.sort(LOG_DESC);

        Map<Long, List<FinSettlement>> settled = loadSettlements(receivableIds);
        Map<Long, PartnerRef> customers = loadCustomers(customerIdsOf(open));

        List<CollectionFollowUpRow> broken = new ArrayList<>();
        List<CollectionFollowUpRow> dueSoon = new ArrayList<>();
        List<CollectionFollowUpRow> never = new ArrayList<>();

        for (FinReceivable ar : open) {
            if (ar.getCustomerId() == null) continue;
            List<FinCollectionLog> logs = logsByReceivable.getOrDefault(ar.getId(), List.of());
            FinCollectionLog current = currentPromise(logs);
            LocalDate due = ar.getDueDate() != null ? ar.getDueDate() : bizDateOf(ar);

            if (current != null) {
                List<FinSettlement> list = settled.get(ar.getId());
                String status = promiseStatus(current, paid(list, current.getCollectDate()),
                        paid(list, current.getPromiseDate()), today);
                if (CollectionLogView.PROMISE_BROKEN.equals(status)) {
                    broken.add(followUpRow(KIND_BROKEN, ar, due, customers, logs, current, today));
                } else if (CollectionLogView.PROMISE_PENDING.equals(status)
                        && ChronoUnit.DAYS.between(today, current.getPromiseDate()) <= soon) {
                    dueSoon.add(followUpRow(KIND_DUE_SOON, ar, due, customers, logs, current, today));
                }
                // KEPT：已兑现，不进清单
            } else if (logs.isEmpty() && due != null && due.isBefore(today)) {
                never.add(followUpRow(KIND_NEVER, ar, due, customers, logs, null, today));
            }
        }

        Comparator<CollectionFollowUpRow> byPromise = Comparator
                .comparing(CollectionFollowUpRow::getPromiseDate, Comparator.nullsLast(Comparator.naturalOrder()));
        broken.sort(byPromise);
        dueSoon.sort(byPromise);
        never.sort(Comparator.comparing(CollectionFollowUpRow::getOverdueDays,
                Comparator.nullsLast(Comparator.reverseOrder())));

        result.setBrokenCount(broken.size());
        result.setDueSoonCount(dueSoon.size());
        result.setNeverCount(never.size());
        result.setTotal(broken.size() + dueSoon.size() + never.size());

        List<CollectionFollowUpRow> all = new ArrayList<>(result.getTotal());
        all.addAll(broken);
        all.addAll(dueSoon);
        all.addAll(never);
        result.setTruncated(all.size() > cap);
        result.setRows(all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all);
        return result;
    }

    // ------------------------------------------------------------------ 承诺计算

    /**
     * 单条记录的承诺状态（§6.1）。顺序不能换：先判兑现，再判日期——
     * 承诺日当天付清必须立刻是 KEPT，当天还没付也不该在早上就判违约。
     *
     * @param paidAtCollect 催收日时点已收（基线）
     * @param paidAtPromise 承诺日时点已收
     */
    /**
     * 承诺天数：PENDING → 距承诺日还剩几天（今天到期 = 0）；BROKEN → 已超几天；KEPT / NONE → null。
     * <p>列表回填与历史明细两处展示口径必须一致，所以只留这一个算法（坑 58 的「同一字段两个出口」）。
     */
    Integer promiseDays(String status, LocalDate promiseDate, LocalDate today) {
        if (promiseDate == null) return null;
        if (CollectionLogView.PROMISE_PENDING.equals(status)) {
            return (int) Math.max(0, ChronoUnit.DAYS.between(today, promiseDate));
        }
        if (CollectionLogView.PROMISE_BROKEN.equals(status)) {
            return (int) ChronoUnit.DAYS.between(promiseDate, today);
        }
        return null;
    }

    String promiseStatus(FinCollectionLog log, BigDecimal paidAtCollect, BigDecimal paidAtPromise, LocalDate today) {
        if (log.getPromiseAmount() == null || log.getPromiseDate() == null) {
            return CollectionLogView.PROMISE_NONE;
        }
        // 基线必须减：客户承诺的是「剩下的钱哪天付」，不减会把催收前已收的算成兑现
        BigDecimal delta = nz(paidAtPromise).subtract(nz(paidAtCollect));
        if (delta.compareTo(log.getPromiseAmount()) >= 0) return CollectionLogView.PROMISE_KEPT;
        if (!today.isAfter(log.getPromiseDate())) return CollectionLogView.PROMISE_PENDING;
        return CollectionLogView.PROMISE_BROKEN;
    }

    /** 当前承诺 = 最新一条带承诺的记录（§6.2）；{@code logs} 必须已按 {@link #LOG_DESC} 排序 */
    private static FinCollectionLog currentPromise(List<FinCollectionLog> logs) {
        for (FinCollectionLog l : logs) {
            if (l.getPromiseAmount() != null) return l;
        }
        return null;
    }

    private CollectionFollowUpRow followUpRow(String kind, FinReceivable ar, LocalDate due,
                                              Map<Long, PartnerRef> customers,
                                              List<FinCollectionLog> logs, FinCollectionLog current,
                                              LocalDate today) {
        CollectionFollowUpRow row = new CollectionFollowUpRow();
        row.setKind(kind);
        row.setReceivableId(ar.getId());
        row.setDocNo(ar.getDocNo());
        row.setCustomerId(ar.getCustomerId());
        PartnerRef ref = customers.get(ar.getCustomerId());
        row.setCustomerName(ref != null ? ref.name() : null);
        row.setAmount(nz(ar.getAmount()));
        // 今天的值，不做时点重放（§6.3）
        row.setOutstanding(nz(ar.getAmount()).subtract(nz(ar.getSettledAmount())));
        row.setDueDate(due);
        row.setOverdueDays(due != null && due.isBefore(today) ? (int) ChronoUnit.DAYS.between(due, today) : 0);
        if (current != null) {
            row.setPromiseDate(current.getPromiseDate());
            row.setPromiseAmount(current.getPromiseAmount());
            row.setPromiseOverdueDays(today.isAfter(current.getPromiseDate())
                    ? (int) ChronoUnit.DAYS.between(current.getPromiseDate(), today) : null);
        }
        if (!logs.isEmpty()) {
            row.setLastCollectDate(logs.get(0).getCollectDate());
            row.setCollectCount(logs.size());
        } else {
            row.setCollectCount(0);
        }
        return row;
    }

    // ------------------------------------------------------------------ 列表回填

    /**
     * 给应收台账的行回填催收概况（次数、最近催收日、当前承诺与状态）。
     *
     * <p>为什么不给每行一个「查看催收」按钮就完事：会计扫列表时最先想知道的是
     * 「这笔有没有人催过、客户答应过什么」。让他在几十行里逐行点开抽屉才能知道，等于没做。
     *
     * <p>成本：一次催收记录查询 + 一次核销查询（都只针对当前页 20 条），与账龄表的取法一致。
     * <p>填充失败不影响列表——取不到就只是少几列信息，不该整个应收台账 500。
     */
    @Transactional(readOnly = true)
    public void fillCollectionSummary(List<FinReceivable> rows) {
        if (rows == null || rows.isEmpty()) return;
        Set<Long> ids = new LinkedHashSet<>();
        for (FinReceivable ar : rows) if (ar.getId() != null) ids.add(ar.getId());
        if (ids.isEmpty()) return;

        Map<Long, List<FinCollectionLog>> logsByReceivable = new HashMap<>();
        for (FinCollectionLog l : loadLogs(ids)) {
            logsByReceivable.computeIfAbsent(l.getReceivableId(), k -> new ArrayList<>()).add(l);
        }
        for (List<FinCollectionLog> ls : logsByReceivable.values()) ls.sort(LOG_DESC);
        Map<Long, List<FinSettlement>> settled = loadSettlements(ids);
        LocalDate today = LocalDate.now();

        for (FinReceivable ar : rows) {
            List<FinCollectionLog> logs = logsByReceivable.getOrDefault(ar.getId(), List.of());
            ar.setCollectCount(logs.size());
            ar.setLastCollectDate(logs.isEmpty() ? null : logs.get(0).getCollectDate());
            FinCollectionLog cur = currentPromise(logs);
            if (cur == null) {
                ar.setPromiseDate(null);
                ar.setPromiseAmount(null);
                ar.setPromiseStatus(CollectionLogView.PROMISE_NONE);
                ar.setPromiseDays(null);
            } else {
                List<FinSettlement> list = settled.get(ar.getId());
                String status = promiseStatus(cur, paid(list, cur.getCollectDate()),
                        paid(list, cur.getPromiseDate()), today);
                ar.setPromiseDate(cur.getPromiseDate());
                ar.setPromiseAmount(cur.getPromiseAmount());
                ar.setPromiseStatus(status);
                ar.setPromiseDays(promiseDays(status, cur.getPromiseDate(), today));
            }
        }
    }

    // ------------------------------------------------------------------ 取数

    /**
     * 批量取这些应收的全部 RECEIVE 核销（金额、日期、作废日），按 targetId 分组。
     * <p>不按 {@code today} 截断：承诺/催收可能是历史时点，调用方自己按时点过滤（{@link #paid}）。
     */
    private Map<Long, List<FinSettlement>> loadSettlements(Collection<Long> receivableIds) {
        Map<Long, List<FinSettlement>> out = new HashMap<>();
        if (receivableIds == null || receivableIds.isEmpty()) return out;
        for (List<Long> chunk : chunks(receivableIds)) {
            for (FinSettlement s : settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                    .eq(FinSettlement::getSettleType, "RECEIVE")
                    .in(FinSettlement::getTargetId, chunk))) {
                if (s.getTargetId() == null) continue;
                out.computeIfAbsent(s.getTargetId(), k -> new ArrayList<>()).add(s);
            }
        }
        return out;
    }

    /**
     * 某张应收截至 {@code asOf} 的已收合计：{@code settle_date <= asOf} 且<b>未被作废</b>。
     *
     * <p><b>这里与账龄表的时点重放刻意不同，别「统一」掉</b>（设计 §6.1）：
     * <ul>
     *   <li>账龄表问「6 月 30 日那天客户欠多少」——那天的收款即使 12 月才发现记错，
     *       6 月 30 日的账面上它就是收到了，所以要用「未作废 或 作废日期 > asOf」
     *       （{@code AgingService.loadSettledMap}，M50/坑 63）。</li>
     *   <li>承诺判定问「客户答应了，兑现了没有」——一笔被作废的收款<b>从来没算兑现过</b>
     *       （作废的语义就是「这笔钱当时记错了」）。所以只看 {@code status <> 'REVERSED'}，
     *       不看作废日期。</li>
     * </ul>
     * 用前者会让「承诺日收到、三天后作废」的承诺永远停在「已兑现」，钱其实没收到、
     * 客户还欠着，但违约清单再也不提它——T13 就是拦这个的。
     */
    private static BigDecimal paid(List<FinSettlement> list, LocalDate asOf) {
        if (list == null || list.isEmpty() || asOf == null) return ZERO;
        BigDecimal sum = ZERO;
        for (FinSettlement s : list) {
            if (s.getSettleDate() == null || s.getSettleDate().isAfter(asOf)) continue;
            if (FinSettlement.STATUS_REVERSED.equals(s.getStatus())) continue;
            sum = sum.add(nz(s.getAmount()));
        }
        return sum;
    }

    private List<FinCollectionLog> loadLogs(Collection<Long> receivableIds) {
        List<FinCollectionLog> out = new ArrayList<>();
        for (List<Long> chunk : chunks(receivableIds)) {
            out.addAll(logMapper.selectList(new LambdaQueryWrapper<FinCollectionLog>()
                    .in(FinCollectionLog::getReceivableId, chunk)));
        }
        return out;
    }

    private Map<Long, FinReceivable> loadReceivables(Collection<Long> ids) {
        Map<Long, FinReceivable> map = new HashMap<>();
        if (ids == null || ids.isEmpty()) return map;
        for (List<Long> chunk : chunks(ids)) {
            for (FinReceivable r : receivableMapper.selectBatchIds(chunk)) map.put(r.getId(), r);
        }
        return map;
    }

    // ------------------------------------------------------------------ 装配

    private List<CollectionLogView> toViews(List<FinCollectionLog> logs, Map<Long, FinReceivable> receivableMap,
                                            Map<Long, List<FinSettlement>> settledMap) {
        LocalDate today = LocalDate.now();

        Set<Long> customerIds = new LinkedHashSet<>();
        Set<Long> userIds = new LinkedHashSet<>();
        for (FinCollectionLog l : logs) {
            if (l.getCustomerId() != null) customerIds.add(l.getCustomerId());
            if (l.getCreatedBy() != null) userIds.add(l.getCreatedBy());
        }
        Map<Long, PartnerRef> customers = loadCustomers(customerIds);
        Map<Long, UserDisplayPort.UserRef> users = loadUsers(userIds);

        List<CollectionLogView> out = new ArrayList<>(logs.size());
        for (FinCollectionLog l : logs) {
            CollectionLogView v = new CollectionLogView();
            v.setId(l.getId());
            v.setReceivableId(l.getReceivableId());
            FinReceivable ar = receivableMap.get(l.getReceivableId());
            if (ar != null) v.setReceivableDocNo(ar.getDocNo());
            v.setCustomerId(l.getCustomerId());
            PartnerRef ref = l.getCustomerId() == null ? null : customers.get(l.getCustomerId());
            v.setCustomerName(ref != null ? ref.name() : null);
            v.setCollectDate(l.getCollectDate());
            v.setMethod(l.getMethod());
            CollectionMethod m = CollectionMethod.of(l.getMethod());
            v.setMethodLabel(m != null ? m.label() : l.getMethod());
            v.setContact(l.getContact());
            v.setContent(l.getContent());
            v.setPromiseDate(l.getPromiseDate());
            v.setPromiseAmount(l.getPromiseAmount());
            v.setNextFollowDate(l.getNextFollowDate());

            List<FinSettlement> list = settledMap.get(l.getReceivableId());
            String status = promiseStatus(l, paid(list, l.getCollectDate()),
                    l.getPromiseDate() == null ? ZERO : paid(list, l.getPromiseDate()), today);
            v.setPromiseStatus(status);
            v.setPromiseDays(promiseDays(status, l.getPromiseDate(), today));

            v.setCollectorId(l.getCreatedBy());
            UserDisplayPort.UserRef u = l.getCreatedBy() == null ? null : users.get(l.getCreatedBy());
            v.setCollectorName(u != null ? u.displayName() : null);
            v.setRemark(l.getRemark());
            v.setCreatedTime(l.getCreatedTime());
            out.add(v);
        }
        return out;
    }

    private Map<Long, PartnerRef> loadCustomers(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<Long, PartnerRef> out = new HashMap<>();
        for (List<Long> chunk : chunks(ids)) {
            out.putAll(requireDirectory().load(PartnerDirectory.TYPE_CUSTOMER, chunk));
        }
        return out;
    }

    private Map<Long, UserDisplayPort.UserRef> loadUsers(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        // 多实现时 getIfAvailable() 会抛 NoUniqueBeanDefinitionException（坑 53）
        return userPortProvider.orderedStream().findFirst()
                .map(port -> port.load(ids))
                .orElse(Map.of());
    }

    // ------------------------------------------------------------------ 小工具

    private static Set<Long> customerIdsOf(List<FinReceivable> list) {
        Set<Long> ids = new LinkedHashSet<>();
        for (FinReceivable r : list) if (r.getCustomerId() != null) ids.add(r.getCustomerId());
        return ids;
    }

    private static LocalDate bizDateOf(FinReceivable ar) {
        if (ar.getBizDate() != null) return ar.getBizDate();
        return ar.getCreatedTime() != null ? ar.getCreatedTime().toLocalDate() : null;
    }

    private FinCollectionLog requireLog(Long id) {
        FinCollectionLog exist = id == null ? null : logMapper.selectById(id);
        if (exist == null) throw new BusinessException(ErrorCode.NOT_FOUND, "催收记录不存在");
        return exist;
    }

    private static void assertFollowDate(LocalDate nextFollowDate, LocalDate collectDate) {
        if (nextFollowDate != null && collectDate != null && nextFollowDate.isBefore(collectDate)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "下次跟进日不能早于催收日期");
        }
    }

    private static void assertLength(String value, int max, String field) {
        if (value != null && value.trim().length() > max) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, field + "不能超过 " + max + " 个字符");
        }
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }

    private static <T> List<List<T>> chunks(Collection<T> src) {
        List<T> list = new ArrayList<>(src);
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += IN_CHUNK) {
            out.add(list.subList(i, Math.min(i + IN_CHUNK, list.size())));
        }
        return out;
    }

    /**
     * 多实现保护（坑 53）：{@code getIfAvailable()} 在有两个实现时会抛
     * {@code NoUniqueBeanDefinitionException}，不是返回 null。
     */
    private PartnerDirectory requireDirectory() {
        return directoryProvider.orderedStream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SYSTEM_ERROR, "客户档案服务不可用"));
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
