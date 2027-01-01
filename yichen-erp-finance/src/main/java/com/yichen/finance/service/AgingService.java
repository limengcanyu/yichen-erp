package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.common.spi.UserDisplayPort;
import com.yichen.finance.dto.AgingDetailRow;
import com.yichen.finance.dto.AgingPartnerRow;
import com.yichen.finance.dto.AgingSalesmanRow;
import com.yichen.finance.dto.AgingSalesmanSummary;
import com.yichen.finance.dto.AgingSalesmanTotal;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.AgingTotal;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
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
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 应收应付账龄表（M50）。
 *
 * <p>口径见 {@code docs/ar-ap-aging-design.md}，八条最容易被改坏的写在下面：
 * <ol>
 *   <li>账龄天数（{@code ageDays}）与逾期天数（{@code overdueDays}）是两个数，分档用前者；
 *       「账龄 20 天但已逾期 5 天」是正常现象，不是 bug。</li>
 *   <li>只统计 asOf 时点未结清的行，已结清的不占一行。</li>
 *   <li>已核销金额靠核销流水<b>重放</b>：{@code settle_date <= asOf AND (未作废 OR 作废日期 > asOf)}，
 *       不能用 {@code fin_receivable.settled_amount}（那是当前值）。</li>
 *   <li>{@code amount} 无历史，历史时点显示当前金额（已知近似，设计 §10）。</li>
 *   <li>{@code biz_date} 可能为 NULL（V58 之前的行），一律回退 {@code created_time::date}，
 *       不允许「NULL 导致整行被丢掉」。</li>
 *   <li>分档边界含上界：30 落 0-30、31 落 31-60、90 落 61-90、91 落 90+；
 *       四档之和恒等于 outstanding。</li>
 *   <li>不做 join，一律「单表取行 → 内存归集」（租户拦截器给 join 每张表拼 tenant_id 会歧义）。</li>
 *   <li>合计是「当前筛选结果的合计」，被过滤掉的行不计入（与 M40「汇总一律全量」相反）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class AgingService {

    public static final String TYPE_RECEIVABLE = "RECEIVABLE";
    public static final String TYPE_PAYABLE = "PAYABLE";
    public static final String BASIS_BIZ_DATE = "BIZ_DATE";
    public static final String BASIS_DUE_DATE = "DUE_DATE";

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    /** 关键字搜索最多解析的往来单位 id 数（防止几万客户把单据全捞进内存） */
    private static final int KEYWORD_PARTNER_LIMIT = 500;
    /** IN 查询分片（与 M29/M40 一致） */
    private static final int IN_CHUNK = 500;
    /** 按业务员分组最多返回的行数（超过截断，合计仍全量） */
    private static final int SALESMAN_ROW_LIMIT = 200;
    /** 业务员关键字搜索上限 */
    private static final int KEYWORD_SALESMAN_LIMIT = 500;
    /** 未分派那一行的展示名（历史单没责任人，不编假名字） */
    public static final String UNSET_SALESMAN_NAME = "未分派（历史单）";

    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinSettlementMapper settlementMapper;

    /**
     * 往来单位编码名称查询。base 模块提供实现（finance 不依赖 base）。
     * <p>多实现时不能 {@code getIfAvailable()}（坑 53），这里 {@code orderedStream()} 取第一个。
     */
    private final ObjectProvider<PartnerDirectory> directoryProvider;

    /**
     * 用户档案（姓名 + 状态）与按姓名搜 id，M84。多实现时同样不能 {@code getIfAvailable()}（坑 53）。
     */
    private final ObjectProvider<UserDisplayPort> userPortProvider;

    // ------------------------------------------------------------------ 汇总

    @Transactional(readOnly = true)
    public AgingSummary summary(String type, LocalDate asOf, String basis, Long partnerId,
                                String keyword, BigDecimal minOutstanding, Boolean onlyOverdue) {
        return summary(type, asOf, basis, partnerId, keyword, minOutstanding, onlyOverdue, true);
    }

    /**
     * @param checkFuture 是否拒绝「截止日晚于今天」。**入口（账龄页面、对账单）为 true**；
     *                    关账检查要问的正是「本月最后一天够不够」，期末日必然晚于今天，
     *                    复用同一入口就会永远 failed + 异常被清单捕获 → 事务被标 rollback-only
     *                    （AGENTS 坑 70：入口层规则被别的服务复用就成硬伤）
     */
    public AgingSummary summary(String type, LocalDate asOf, String basis, Long partnerId,
                                String keyword, BigDecimal minOutstanding, Boolean onlyOverdue,
                                boolean checkFuture) {
        String t = normalizeType(type);
        LocalDate day = normalizeAsOf(asOf, checkFuture);
        String b = normalizeBasis(basis);

        List<Long> keywordIds = null;
        if (StringUtils.hasText(keyword)) {
            keywordIds = requireDirectory().search(partnerType(t), keyword.trim(), KEYWORD_PARTNER_LIMIT);
            if (keywordIds.isEmpty()) return emptySummary(t, day, b);
        }

        List<OpenLine> lines = loadOpenLines(t, day, partnerId, keywordIds);

        // 按往来单位归集
        Map<Long, AgingPartnerRow> agg = new LinkedHashMap<>();
        for (OpenLine l : lines) {
            int age = ageDays(b, l, day);
            int overdue = overdueDays(l.dueDate(), day);
            AgingPartnerRow row = agg.computeIfAbsent(l.partnerId(), k -> {
                AgingPartnerRow r = new AgingPartnerRow();
                r.setPartnerId(k);
                return r;
            });
            bucket(row, age, overdue, l.outstanding());
        }

        List<AgingPartnerRow> rows = new ArrayList<>(agg.values());
        // 名称回填（已软删的单位查不到名称，前端回退显示 id，不 500）
        fillPartnerNames(partnerType(t), rows);

        // 结果过滤：被过滤掉的行不进合计（口径⑧）
        if (minOutstanding != null) {
            rows.removeIf(r -> r.getOutstanding().compareTo(minOutstanding) < 0);
        }
        if (Boolean.TRUE.equals(onlyOverdue)) {
            rows.removeIf(r -> r.getOverdueAmount().signum() <= 0);
        }

        rows.sort(Comparator.comparing(AgingPartnerRow::getOutstanding).reversed()
                .thenComparing(Comparator.comparingInt(AgingPartnerRow::getMaxOverdueDays).reversed())
                .thenComparing(r -> r.getPartnerCode() == null ? "" : r.getPartnerCode()));

        AgingSummary resp = new AgingSummary();
        resp.setAsOf(day);
        resp.setBasis(b);
        resp.setType(t);
        resp.setRows(rows);
        resp.setTotal(sum(rows));
        return resp;
    }

    // ------------------------------------------------------------------ 明细

    @Transactional(readOnly = true)
    public List<AgingDetailRow> detail(String type, Long partnerId, LocalDate asOf, String basis) {
        if (partnerId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定往来单位");
        }
        String t = normalizeType(type);
        LocalDate day = normalizeAsOf(asOf, true);
        String b = normalizeBasis(basis);

        List<AgingDetailRow> out = new ArrayList<>();
        for (OpenLine l : loadOpenLines(t, day, partnerId, null)) {
            AgingDetailRow row = new AgingDetailRow();
            row.setId(l.id());
            row.setDocNo(l.docNo());
            row.setBizType(l.bizType());
            row.setBizNo(l.bizNo());
            row.setBizDate(l.bizDate());
            row.setDueDate(l.dueDate());
            row.setAmount(l.amount());
            row.setSettledAmount(l.amount().subtract(l.outstanding()));
            row.setOutstanding(l.outstanding());
            row.setAgeDays(ageDays(b, l, day));
            row.setOverdueDays(overdueDays(l.dueDate(), day));
            out.add(row);
        }
        // 最老的在前；业务日期缺失的排最后
        out.sort(Comparator.comparing(AgingDetailRow::getBizDate,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    // ------------------------------------------------------------------ 按业务员

    /**
     * 按业务员的应收账龄（M84）。
     *
     * <p><b>只按应收</b>：应付侧没有「采购员」主数据，强行分组会得到一列全是「未分派」。
     *
     * <p><b>归集口径是应收行上的快照</b>（{@code fin_receivable.salesman_id}），
     * 不是客户当前归属——客户从张三转给李四，张三历史上卖出去、还没收回来的钱仍算张三的。
     * 跟着客户当前归属走会让「历史欠款」随主数据变更漂移，财务上不能接受。
     *
     * <p>取数完全复用 {@link #loadOpenLines}：两套分组必须共用同一份「未结金额」算法
     * （重放核销流水 + 缺业务日回退 created_time），否则会出现「按单位 100 / 按业务员 102」。
     */
    @Transactional(readOnly = true)
    public AgingSalesmanSummary bySalesman(LocalDate asOf, String basis, String keyword,
                                           BigDecimal minOutstanding, Boolean onlyOverdue) {
        LocalDate day = normalizeAsOf(asOf, true);
        String b = normalizeBasis(basis);

        // 关键字走 sys_user（按业务员），不是往来单位目录——两者不能共用那一段代码
        List<Long> keywordIds = null;
        if (StringUtils.hasText(keyword)) {
            keywordIds = requireUserPort().searchIds(keyword.trim(), KEYWORD_SALESMAN_LIMIT);
            if (keywordIds.isEmpty()) return emptySalesmanSummary(day, b);
        }

        List<OpenLine> lines = loadOpenLines(TYPE_RECEIVABLE, day, null, null);

        Map<Long, AgingSalesmanRow> agg = new LinkedHashMap<>();
        for (OpenLine l : lines) {
            // 关键字命中集不包含 null：未分派行不是某个人，不该被「搜张三」搜出来
            if (keywordIds != null && (l.salesmanId() == null || !keywordIds.contains(l.salesmanId()))) {
                continue;
            }
            int age = ageDays(b, l, day);
            int overdue = overdueDays(l.dueDate(), day);
            AgingSalesmanRow row = agg.computeIfAbsent(l.salesmanId(), k -> {
                AgingSalesmanRow r = new AgingSalesmanRow();
                r.setSalesmanId(k);
                return r;
            });
            bucket(row, age, overdue, l.outstanding());
        }

        List<AgingSalesmanRow> rows = new ArrayList<>(agg.values());
        fillSalesmanNames(rows);

        // 结果过滤：被过滤掉的行不进合计（M50 口径⑧）
        if (minOutstanding != null) {
            rows.removeIf(r -> r.getOutstanding().compareTo(minOutstanding) < 0);
        }
        if (Boolean.TRUE.equals(onlyOverdue)) {
            rows.removeIf(r -> r.getOverdueAmount().signum() <= 0);
        }

        // 未分派永远排最后：它不是一个人，混在业务员中间会让人以为系统里有个叫「未分派」的员工
        rows.sort(Comparator
                .comparing((AgingSalesmanRow r) -> r.getSalesmanId() == null)
                .thenComparing(AgingSalesmanRow::getOutstanding, Comparator.reverseOrder())
                .thenComparing(Comparator.comparingInt(AgingSalesmanRow::getMaxOverdueDays).reversed())
                .thenComparing(r -> r.getSalesmanName() == null ? "" : r.getSalesmanName()));

        AgingSalesmanSummary resp = new AgingSalesmanSummary();
        resp.setAsOf(day);
        resp.setBasis(b);
        resp.setType(TYPE_RECEIVABLE);
        // 合计在截断前算：合计回答「一共还有多少没收」，不该因展示截断而变小
        resp.setTotal(sumSalesman(rows));
        if (rows.size() > SALESMAN_ROW_LIMIT) {
            resp.setRows(new ArrayList<>(rows.subList(0, SALESMAN_ROW_LIMIT)));
            resp.setTruncated(true);
        } else {
            resp.setRows(rows);
        }
        return resp;
    }

    /** 合计行（按业务员版）。口径同 {@link AgingTotal}：只算传进来的行。 */
    private static AgingSalesmanTotal sumSalesman(List<AgingSalesmanRow> rows) {
        AgingSalesmanTotal t = new AgingSalesmanTotal();
        int salesmanCount = 0;
        for (AgingSalesmanRow r : rows) {
            t.setBucket0To30(t.getBucket0To30().add(r.getBucket0To30()));
            t.setBucket31To60(t.getBucket31To60().add(r.getBucket31To60()));
            t.setBucket61To90(t.getBucket61To90().add(r.getBucket61To90()));
            t.setBucketOver90(t.getBucketOver90().add(r.getBucketOver90()));
            t.setOutstanding(t.getOutstanding().add(r.getOutstanding()));
            t.setOverdueAmount(t.getOverdueAmount().add(r.getOverdueAmount()));
            t.setOpenCount(t.getOpenCount() + r.getOpenCount());
            if (r.getSalesmanId() != null) salesmanCount++;
        }
        t.setSalesmanCount(salesmanCount);
        return t;
    }

    /**
     * 回填业务员姓名与状态。
     * <p>三种兜底都不许让行消失：未分派 → 固定文案；已停用 → 姓名照显 + 状态 DISABLED；
     * 已逻辑删除（查不到档案）→ 回退 {@code 业务员#id}，金额照算。
     */
    private void fillSalesmanNames(List<AgingSalesmanRow> rows) {
        if (rows.isEmpty()) return;
        List<Long> ids = rows.stream().map(AgingSalesmanRow::getSalesmanId).filter(Objects::nonNull).toList();
        Map<Long, UserDisplayPort.UserRef> refs = ids.isEmpty()
                ? Map.of()
                : requireUserPort().load(ids);
        for (AgingSalesmanRow r : rows) {
            if (r.getSalesmanId() == null) {
                r.setSalesmanName(UNSET_SALESMAN_NAME);
                continue;
            }
            UserDisplayPort.UserRef ref = refs.get(r.getSalesmanId());
            if (ref == null) {
                r.setSalesmanName("业务员#" + r.getSalesmanId());
                continue;
            }
            r.setSalesmanName(ref.displayName());
            r.setSalesmanStatus(ref.status());
        }
    }

    private UserDisplayPort requireUserPort() {
        return userPortProvider.orderedStream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SYSTEM_ERROR, "用户档案组件不可用，无法按业务员生成账龄表"));
    }

    private static AgingSalesmanSummary emptySalesmanSummary(LocalDate asOf, String basis) {
        AgingSalesmanSummary s = new AgingSalesmanSummary();
        s.setAsOf(asOf);
        s.setBasis(basis);
        s.setType(TYPE_RECEIVABLE);
        return s;
    }

    // ------------------------------------------------------------------ 取数

    /**
     * 取 asOf 时点未结的单据行。
     * <p>性质：单表条件查询（无 join）→ 核销流水聚合 → 内存做差 → 只留 &gt; 0。
     */
    private List<OpenLine> loadOpenLines(String type, LocalDate asOf, Long partnerId, List<Long> keywordIds) {
        boolean receivable = TYPE_RECEIVABLE.equals(type);
        Map<Long, BigDecimal> settledMap = loadSettledMap(receivable, asOf);
        List<OpenLine> out = new ArrayList<>();

        if (receivable) {
            LambdaQueryWrapper<FinReceivable> w = new LambdaQueryWrapper<FinReceivable>()
                    .apply("COALESCE(biz_date, created_time::date) <= {0}", asOf);
            if (partnerId != null) w.eq(FinReceivable::getCustomerId, partnerId);
            if (keywordIds != null) w.in(FinReceivable::getCustomerId, keywordIds);
            for (FinReceivable ar : receivableMapper.selectList(w)) {
                BigDecimal amount = nz(ar.getAmount());
                BigDecimal outstanding = amount.subtract(settledMap.getOrDefault(ar.getId(), ZERO));
                if (outstanding.signum() > 0) {
                    out.add(new OpenLine(ar.getId(), ar.getCustomerId(), ar.getDocNo(), ar.getBizType(), ar.getBizNo(),
                            fallbackDate(ar.getBizDate(), ar.getCreatedTime()), ar.getDueDate(),
                            amount, outstanding, ar.getSalesmanId()));
                }
            }
        } else {
            LambdaQueryWrapper<FinPayable> w = new LambdaQueryWrapper<FinPayable>()
                    .apply("COALESCE(biz_date, created_time::date) <= {0}", asOf);
            if (partnerId != null) w.eq(FinPayable::getSupplierId, partnerId);
            if (keywordIds != null) w.in(FinPayable::getSupplierId, keywordIds);
            for (FinPayable ap : payableMapper.selectList(w)) {
                BigDecimal amount = nz(ap.getAmount());
                BigDecimal outstanding = amount.subtract(settledMap.getOrDefault(ap.getId(), ZERO));
                if (outstanding.signum() > 0) {
                    out.add(new OpenLine(ap.getId(), ap.getSupplierId(), ap.getDocNo(), ap.getBizType(), ap.getBizNo(),
                            fallbackDate(ap.getBizDate(), ap.getCreatedTime()), ap.getDueDate(),
                            amount, outstanding, null));
                }
            }
        }
        return out;
    }

    /**
     * asOf 时点「已核销」聚合：targetId → 金额合计。
     *
     * <p>两个条件缺一不可：
     * <ul>
     *   <li>{@code settle_date <= asOf}：这天的核销还没发生</li>
     *   <li>{@code status <> 'REVERSED' OR 作废日期 > asOf}：当时还没被作废。
     *       一笔 6 月收的款、12 月才作废，问 9 月的账龄必须算它已经收到了——
     *       只写 {@code status='NORMAL'} 会把历史时点算成「一直没收钱」。</li>
     * </ul>
     * {@code reversed_date} 为 NULL 的老作废行回退 {@code updated_time::date}（V58 回填过，双保险）。
     */
    private Map<Long, BigDecimal> loadSettledMap(boolean receivable, LocalDate asOf) {
        List<FinSettlement> list = settlementMapper.selectList(new LambdaQueryWrapper<FinSettlement>()
                .eq(FinSettlement::getSettleType, receivable ? "RECEIVE" : "PAY")
                .apply("settle_date <= {0}", asOf)
                .apply("(status <> 'REVERSED' OR COALESCE(reversed_date, updated_time::date) > {0})", asOf));
        Map<Long, BigDecimal> map = new HashMap<>();
        for (FinSettlement s : list) {
            if (s.getTargetId() == null) continue;
            map.merge(s.getTargetId(), nz(s.getAmount()), BigDecimal::add);
        }
        return map;
    }

    // ------------------------------------------------------------------ 计算

    /**
     * 账龄天数 = asOf − 基准日（{@code basis=DUE_DATE} 且到期日存在时取到期日，否则取业务日期）。
     * <p>基准日晚于 asOf（未到期）时归 0，落 0-30 档——「还没到期」属于最新，不是负账龄。
     */
    private static int ageDays(String basis, OpenLine l, LocalDate asOf) {
        LocalDate base = BASIS_DUE_DATE.equals(basis) && l.dueDate() != null ? l.dueDate() : l.bizDate();
        if (base == null) return 0;
        long days = ChronoUnit.DAYS.between(base, asOf);
        return days < 0 ? 0 : (int) days;
    }

    /** 逾期天数 = asOf − 到期日，未逾期（含无到期日）为 0。 */
    private static int overdueDays(LocalDate dueDate, LocalDate asOf) {
        if (dueDate == null) return 0;
        long days = ChronoUnit.DAYS.between(dueDate, asOf);
        return days < 0 ? 0 : (int) days;
    }

    /**
     * 档位：0=0~30 / 1=31~60 / 2=61~90 / 3=90+。
     * <p>按往来单位与按业务员<b>必须共用这一个判断</b>，否则两套分组会给出不同的四档数字。
     * 边界含上界（30 / 60 / 90 分别落前三档）。
     */
    private static int bucketIndex(int ageDays) {
        if (ageDays <= 30) return 0;
        if (ageDays <= 60) return 1;
        if (ageDays <= 90) return 2;
        return 3;
    }

    /** 落档 + 累加。 */
    private static void bucket(AgingPartnerRow r, int ageDays, int overdueDays, BigDecimal amount) {
        switch (bucketIndex(ageDays)) {
            case 0 -> r.setBucket0To30(r.getBucket0To30().add(amount));
            case 1 -> r.setBucket31To60(r.getBucket31To60().add(amount));
            case 2 -> r.setBucket61To90(r.getBucket61To90().add(amount));
            default -> r.setBucketOver90(r.getBucketOver90().add(amount));
        }
        r.setOutstanding(r.getOutstanding().add(amount));
        r.setOpenCount(r.getOpenCount() + 1);
        if (overdueDays > 0) {
            r.setOverdueAmount(r.getOverdueAmount().add(amount));
            if (overdueDays > r.getMaxOverdueDays()) r.setMaxOverdueDays(overdueDays);
        }
    }

    /** 落档 + 累加（按业务员那一版）。 */
    private static void bucket(AgingSalesmanRow r, int ageDays, int overdueDays, BigDecimal amount) {
        switch (bucketIndex(ageDays)) {
            case 0 -> r.setBucket0To30(r.getBucket0To30().add(amount));
            case 1 -> r.setBucket31To60(r.getBucket31To60().add(amount));
            case 2 -> r.setBucket61To90(r.getBucket61To90().add(amount));
            default -> r.setBucketOver90(r.getBucketOver90().add(amount));
        }
        r.setOutstanding(r.getOutstanding().add(amount));
        r.setOpenCount(r.getOpenCount() + 1);
        if (overdueDays > 0) {
            r.setOverdueAmount(r.getOverdueAmount().add(amount));
            if (overdueDays > r.getMaxOverdueDays()) r.setMaxOverdueDays(overdueDays);
        }
    }

    private static AgingTotal sum(List<AgingPartnerRow> rows) {
        AgingTotal t = new AgingTotal();
        for (AgingPartnerRow r : rows) {
            t.setBucket0To30(t.getBucket0To30().add(r.getBucket0To30()));
            t.setBucket31To60(t.getBucket31To60().add(r.getBucket31To60()));
            t.setBucket61To90(t.getBucket61To90().add(r.getBucket61To90()));
            t.setBucketOver90(t.getBucketOver90().add(r.getBucketOver90()));
            t.setOutstanding(t.getOutstanding().add(r.getOutstanding()));
            t.setOverdueAmount(t.getOverdueAmount().add(r.getOverdueAmount()));
            t.setOpenCount(t.getOpenCount() + r.getOpenCount());
        }
        t.setPartnerCount(rows.size());
        return t;
    }

    // ------------------------------------------------------------------ 辅助

    private void fillPartnerNames(String partnerType, List<AgingPartnerRow> rows) {
        if (rows.isEmpty()) return;
        List<Long> ids = rows.stream().map(AgingPartnerRow::getPartnerId).toList();
        Map<Long, PartnerRef> refs = new HashMap<>();
        PartnerDirectory dir = requireDirectory();
        for (int i = 0; i < ids.size(); i += IN_CHUNK) {
            Collection<Long> chunk = ids.subList(i, Math.min(i + IN_CHUNK, ids.size()));
            refs.putAll(dir.load(partnerType, chunk));
        }
        for (AgingPartnerRow r : rows) {
            PartnerRef ref = refs.get(r.getPartnerId());
            if (ref != null) {
                r.setPartnerCode(ref.code());
                r.setPartnerName(ref.name());
            }
        }
    }

    /**
     * 取往来单位查询实现。
     * <p>拿不到实现时（理论上单模块部署）关键字搜索与名称回填都做不到，直接报错比静默返回全部更诚实。
     */
    private PartnerDirectory requireDirectory() {
        return directoryProvider.orderedStream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.SYSTEM_ERROR, "往来单位查询组件不可用，无法生成账龄表"));
    }

    private static String partnerType(String type) {
        return TYPE_RECEIVABLE.equals(type) ? PartnerDirectory.TYPE_CUSTOMER : PartnerDirectory.TYPE_SUPPLIER;
    }

    private static String normalizeType(String type) {
        if (!StringUtils.hasText(type)) return TYPE_RECEIVABLE;
        String t = type.trim().toUpperCase();
        if (!TYPE_RECEIVABLE.equals(t) && !TYPE_PAYABLE.equals(t)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账龄类型只支持 RECEIVABLE / PAYABLE");
        }
        return t;
    }

    private static String normalizeBasis(String basis) {
        if (!StringUtils.hasText(basis)) return BASIS_BIZ_DATE;
        String b = basis.trim().toUpperCase();
        if (!BASIS_BIZ_DATE.equals(b) && !BASIS_DUE_DATE.equals(b)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "账龄基准只支持 BIZ_DATE / DUE_DATE");
        }
        return b;
    }

    private static LocalDate normalizeAsOf(LocalDate asOf, boolean checkFuture) {
        LocalDate day = asOf != null ? asOf : LocalDate.now();
        if (checkFuture && day.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "截止日不能晚于今天");
        }
        return day;
    }

    private static AgingSummary emptySummary(String type, LocalDate asOf, String basis) {
        AgingSummary s = new AgingSummary();
        s.setType(type);
        s.setAsOf(asOf);
        s.setBasis(basis);
        s.setTotal(new AgingTotal());
        return s;
    }

    private static LocalDate fallbackDate(LocalDate bizDate, LocalDateTime createdTime) {
        if (bizDate != null) return bizDate;
        return createdTime != null ? createdTime.toLocalDate() : null;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }

    /** 一张未结单据在 asOf 时点的样子（内部结构，不对外） */
    private record OpenLine(Long id, Long partnerId, String docNo, String bizType, String bizNo,
                            LocalDate bizDate, LocalDate dueDate, BigDecimal amount, BigDecimal outstanding,
                            Long salesmanId) {
    }
}
