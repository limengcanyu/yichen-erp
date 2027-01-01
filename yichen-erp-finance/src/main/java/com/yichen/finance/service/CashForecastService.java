package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.ErrorCode;
import com.yichen.common.BusinessException;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.dto.CashForecastBucket;
import com.yichen.finance.dto.CashForecastItem;
import com.yichen.finance.dto.CashForecastView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinBillPayable;
import com.yichen.finance.entity.FinBillReceivable;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinPrepayment;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinBillPayableMapper;
import com.yichen.finance.mapper.FinBillReceivableMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinPrepaymentMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 资金计划：未来现金头寸预测（M143，设计见 {@code docs/cash-forecast-design.md}）。
 *
 * <p>把「已经成立的债权债务」按<b>到期日</b>排到七个时间桶里，加上起点银行余额，算出逐桶净额与累计头寸，
 * 任一桶累计为负就是资金缺口。四家对标（SAP {@code FF7B}、Oracle Cash Forecast、用友资金预测、金蝶资金计划）
 * 的共同口径是「只算已成立、不算猜的」，所以工资/房租/税金这类未开单支出不进本表（D8）。
 *
 * <p><b>三条最容易写错的纪律</b>：
 * <ul>
 *   <li>应收/应付只认未结且有金额的（D3/D5）：已结清的钱本来就在起点余额里，再算一次就是双算；</li>
 *   <li>票据只认「未动作」状态（D4/D6）：{@code COLLECTED/DISCOUNTED/ENDORSED/PAID} 的钱已经到账或已付出，
 *       {@code DISHONORED} 已经转成新的应收/应付行——票据侧再算一次就是同一笔钱两遍；</li>
 *   <li>起点余额走总账 {@code is_cash} 科目（D1），不读银行对账单：对账单只覆盖已导入的账户与期间。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class CashForecastService {

    /** 时间桶键（顺序即页面展示顺序） */
    public static final String BUCKET_OVERDUE = "OVERDUE";
    public static final String BUCKET_D0_7 = "D0_7";
    public static final String BUCKET_D8_14 = "D8_14";
    public static final String BUCKET_D15_30 = "D15_30";
    public static final String BUCKET_D31_60 = "D31_60";
    public static final String BUCKET_D61_90 = "D61_90";
    public static final String BUCKET_D90P = "D90P";
    public static final String BUCKET_NO_DUE = "NO_DUE";

    public static final List<String> BUCKET_KEYS = List.of(
            BUCKET_OVERDUE, BUCKET_D0_7, BUCKET_D8_14, BUCKET_D15_30,
            BUCKET_D31_60, BUCKET_D61_90, BUCKET_D90P, BUCKET_NO_DUE);

    public static final String TYPE_AR = "AR";
    public static final String TYPE_AP = "AP";
    public static final String TYPE_BR = "BR";
    public static final String TYPE_BP = "BP";

    public static final String DIR_IN = "IN";
    public static final String DIR_OUT = "OUT";

    /** 应收/应付的未结状态（与 ArapService 的筛选口径一致，D3/D5） */
    private static final List<String> OPEN_STATUSES = List.of("OPEN", "PARTIAL");
    /** 明细上限：汇总永远是全量，只有明细被截断（坑 41 的同一条纪律） */
    private static final int ITEM_CAP = 2000;
    private static final int DEFAULT_DAYS = 90;
    private static final int MAX_DAYS = 3650;

    private static final Map<String, String> LABELS;

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(BUCKET_OVERDUE, "已逾期");
        labels.put(BUCKET_D0_7, "0~7 天");
        labels.put(BUCKET_D8_14, "8~14 天");
        labels.put(BUCKET_D15_30, "15~30 天");
        labels.put(BUCKET_D31_60, "31~60 天");
        labels.put(BUCKET_D61_90, "61~90 天");
        labels.put(BUCKET_D90P, "90 天以上");
        labels.put(BUCKET_NO_DUE, "无到期日");
        LABELS = java.util.Collections.unmodifiableMap(labels);
    }

    private final FinAccountMapper accountMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    private final FinBillReceivableMapper billReceivableMapper;
    private final FinBillPayableMapper billPayableMapper;
    private final FinPrepaymentMapper prepaymentMapper;
    private final FinanceService financeService;
    /** 客户/供应商名称：finance 不依赖 base，走 common 的 SPI（多实现必须自己遍历择一，坑 53） */
    private final ObjectProvider<PartnerDirectory> partnerDirectory;

    public CashForecastView forecast(LocalDate asOf, Boolean includeOverdue, Integer days) {
        LocalDate date = asOf == null ? LocalDate.now() : asOf;
        boolean withOverdue = includeOverdue == null || includeOverdue;
        int range = days == null ? DEFAULT_DAYS : days;
        if (range < 1 || range > MAX_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "明细展开天数需在 1~" + MAX_DAYS + " 之间");
        }
        requireNotBeforeBooks(date);

        CashForecastView view = new CashForecastView();
        view.setAsOf(date);
        view.setDays(range);

        // ---------------- D1 起点余额：总账现金科目
        List<FinAccount> accounts = accountMapper.selectList(null);
        Map<String, FinAccount> byCode = new LinkedHashMap<>();
        Set<String> cashCodes = new LinkedHashSet<>();
        for (FinAccount a : accounts) {
            byCode.put(a.getCode(), a);
            if (Boolean.TRUE.equals(a.getIsCash())) cashCodes.add(a.getCode());
        }
        BigDecimal opening = BigDecimal.ZERO;
        if (!cashCodes.isEmpty()) {
            for (SubjectBalanceRow row : financeService.subjectBalance(null, date)) {
                if (!cashCodes.contains(row.getSubjectCode())) continue;
                BigDecimal balance = nz(row.getBalance());
                if (balance.signum() == 0) continue;
                CashForecastView.CashAccountRow line = new CashForecastView.CashAccountRow();
                line.setCode(row.getSubjectCode());
                line.setName(row.getSubjectName() == null ? row.getSubjectCode() : row.getSubjectName());
                line.setBalance(scale(balance));
                view.getAccounts().add(line);
                opening = opening.add(balance);
            }
        }
        view.setOpeningCash(scale(opening));

        // ---------------- 取数：四个来源，全部只取「未结/未动作」
        Map<String, Acc> buckets = new LinkedHashMap<>();
        for (String key : BUCKET_KEYS) buckets.put(key, new Acc());
        List<CashForecastItem> items = new ArrayList<>();
        Map<Long, String> customerNames = new HashMap<>();
        Map<Long, String> supplierNames = new HashMap<>();

        List<FinReceivable> receivables = receivableMapper.selectList(new LambdaQueryWrapper<FinReceivable>()
                .in(FinReceivable::getStatus, OPEN_STATUSES));
        Set<Long> customerIds = new LinkedHashSet<>();
        for (FinReceivable ar : receivables) {
            BigDecimal open = nz(ar.getAmount()).subtract(nz(ar.getSettledAmount()));
            if (open.signum() <= 0) continue; // 一分未结的行没有现金意义，也会污染笔数
            CashForecastItem item = build(TYPE_AR, DIR_IN, ar.getDocNo(), ar.getDueDate(), open, date);
            item.setPartyName(idOf(ar.getCustomerId()));
            add(buckets, items, item);
            if (ar.getCustomerId() != null) customerIds.add(ar.getCustomerId());
        }

        List<FinPayable> payables = payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                .in(FinPayable::getStatus, OPEN_STATUSES));
        Set<Long> supplierIds = new LinkedHashSet<>();
        for (FinPayable ap : payables) {
            BigDecimal open = nz(ap.getAmount()).subtract(nz(ap.getSettledAmount()));
            if (open.signum() <= 0) continue;
            CashForecastItem item = build(TYPE_AP, DIR_OUT, ap.getDocNo(), ap.getDueDate(), open, date);
            item.setPartyName(idOf(ap.getSupplierId()));
            add(buckets, items, item);
            if (ap.getSupplierId() != null) supplierIds.add(ap.getSupplierId());
        }

        // D4：应收票据只认 RECEIVED——已收/已贴现/已背书的钱都已在余额或已变成付款
        for (FinBillReceivable br : billReceivableMapper.selectList(new LambdaQueryWrapper<FinBillReceivable>()
                .eq(FinBillReceivable::getStatus, FinBillReceivable.STATUS_RECEIVED))) {
            BigDecimal amount = nz(br.getAmount());
            if (amount.signum() <= 0) continue;
            CashForecastItem item = build(TYPE_BR, DIR_IN, br.getDocNo(), br.getDueDate(), amount, date);
            item.setPartyName(br.getCustomerName());
            add(buckets, items, item);
        }

        // D6：应付票据只认 ISSUED——PAID 已在余额里，DISHONORED 已转成新的应付行（双算陷阱）
        for (FinBillPayable bp : billPayableMapper.selectList(new LambdaQueryWrapper<FinBillPayable>()
                .eq(FinBillPayable::getStatus, FinBillPayable.STATUS_ISSUED))) {
            BigDecimal amount = nz(bp.getAmount());
            if (amount.signum() <= 0) continue;
            CashForecastItem item = build(TYPE_BP, DIR_OUT, bp.getDocNo(), bp.getDueDate(), amount, date);
            item.setPartyName(bp.getSupplierName());
            add(buckets, items, item);
        }

        // ---------------- D7 已预付未核销：钱已付出，不进流出，只做风险提示
        BigDecimal prepaidOpen = BigDecimal.ZERO;
        int prepaidCount = 0;
        for (FinPrepayment pre : prepaymentMapper.selectList(new LambdaQueryWrapper<FinPrepayment>()
                .in(FinPrepayment::getStatus, OPEN_STATUSES))) {
            BigDecimal open = nz(pre.getAmount()).subtract(nz(pre.getAppliedAmount()));
            if (open.signum() <= 0) continue;
            prepaidOpen = prepaidOpen.add(open);
            prepaidCount++;
        }
        view.setPrepaidOpen(scale(prepaidOpen));
        view.setPrepaidCount(prepaidCount);

        // ---------------- 名称回填（先收集 id，最后批量 load，避免 N+1）
        fillNames(customerNames, PARTNER_CUSTOMER, customerIds);
        fillNames(supplierNames, PARTNER_SUPPLIER, supplierIds);

        // ---------------- 组装桶 + 累计头寸
        BigDecimal position = opening;
        BigDecimal inflowTotal = BigDecimal.ZERO;
        BigDecimal outflowTotal = BigDecimal.ZERO;
        for (String key : BUCKET_KEYS) {
            Acc acc = buckets.get(key);
            CashForecastBucket bucket = new CashForecastBucket();
            bucket.setBucketKey(key);
            bucket.setBucketLabel(LABELS.get(key));
            bucket.setInflow(scale(acc.in));
            bucket.setOutflow(scale(acc.out));
            bucket.setNet(scale(acc.in.subtract(acc.out)));
            bucket.setCountIn(acc.countIn);
            bucket.setCountOut(acc.countOut);
            bucket.setFirstDueDate(acc.first);
            boolean included = !BUCKET_NO_DUE.equals(key)
                    && !(BUCKET_OVERDUE.equals(key) && !withOverdue);
            bucket.setIncluded(included);
            if (included) {
                position = position.add(bucket.getNet());
                bucket.setPosition(scale(position));
                inflowTotal = inflowTotal.add(bucket.getInflow());
                outflowTotal = outflowTotal.add(bucket.getOutflow());
                if (position.signum() < 0) {
                    CashForecastView.CashGap gap = new CashForecastView.CashGap();
                    gap.setBucketKey(key);
                    gap.setBucketLabel(LABELS.get(key));
                    gap.setShortfall(scale(position.negate()));
                    gap.setFirstDueDate(acc.first);
                    view.getGaps().add(gap);
                }
            } else if (BUCKET_NO_DUE.equals(key)) {
                view.setNoDueInflow(bucket.getInflow());
                view.setNoDueOutflow(bucket.getOutflow());
                view.setNoDueCount(acc.countIn + acc.countOut);
            }
            view.getBuckets().add(bucket);
        }
        view.setInflowTotal(scale(inflowTotal));
        view.setOutflowTotal(scale(outflowTotal));
        view.setNetTotal(scale(inflowTotal.subtract(outflowTotal)));
        view.setPositionEnd(scale(opening.add(inflowTotal).subtract(outflowTotal)));

        // ---------------- 明细：按 days 过滤 + 上限（只影响明细，汇总已全量算完）
        LocalDate horizon = date.plusDays(range);
        List<CashForecastItem> visible = new ArrayList<>();
        for (CashForecastItem item : items) {
            item.setPartyName(fill(item.getType(), item.getPartyName(), customerNames, supplierNames));
            if (item.getDueDate() != null && item.getDueDate().isAfter(horizon)) {
                view.setTruncated(true);
                continue;
            }
            visible.add(item);
        }
        visible.sort(Comparator
                .comparing((CashForecastItem i) -> i.getDueDate() == null)
                .thenComparing(CashForecastItem::getDueDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CashForecastItem::getType)
                .thenComparing(CashForecastItem::getDocNo));
        if (visible.size() > ITEM_CAP) {
            view.setItems(new ArrayList<>(visible.subList(0, ITEM_CAP)));
            view.setTruncated(true);
        } else {
            view.setItems(visible);
        }

        view.setNotes(buildNotes(view, withOverdue, range));
        return view;
    }

    // ---------------------------------------------------------------- 内部

    private static final String PARTNER_CUSTOMER = PartnerDirectory.TYPE_CUSTOMER;
    private static final String PARTNER_SUPPLIER = PartnerDirectory.TYPE_SUPPLIER;

    /** 桶累加器 */
    private static final class Acc {
        private BigDecimal in = BigDecimal.ZERO;
        private BigDecimal out = BigDecimal.ZERO;
        private int countIn;
        private int countOut;
        private LocalDate first;
    }

    private CashForecastItem build(String type, String direction, String docNo, LocalDate dueDate,
                                   BigDecimal amount, LocalDate asOf) {
        CashForecastItem item = new CashForecastItem();
        item.setType(type);
        item.setDirection(direction);
        item.setDocNo(docNo);
        item.setDueDate(dueDate);
        item.setAmount(scale(amount));
        item.setBucketKey(bucketOf(dueDate, asOf));
        item.setOverdueDays(dueDate == null || !dueDate.isBefore(asOf) ? 0 : ChronoUnit.DAYS.between(dueDate, asOf));
        return item;
    }

    private static void add(Map<String, Acc> buckets, List<CashForecastItem> items, CashForecastItem item) {
        Acc acc = buckets.get(item.getBucketKey());
        if (acc == null) {
            acc = new Acc();
            buckets.put(item.getBucketKey(), acc);
        }
        if (DIR_IN.equals(item.getDirection())) {
            acc.in = acc.in.add(item.getAmount());
            acc.countIn++;
        } else {
            acc.out = acc.out.add(item.getAmount());
            acc.countOut++;
        }
        if (item.getDueDate() != null && (acc.first == null || item.getDueDate().isBefore(acc.first))) {
            acc.first = item.getDueDate();
        }
        items.add(item);
    }

    /** 到期日 → 桶：边界含上界（asOf+7 落 0~7），无到期日单列（D2） */
    static String bucketOf(LocalDate dueDate, LocalDate asOf) {
        if (dueDate == null) return BUCKET_NO_DUE;
        if (dueDate.isBefore(asOf)) return BUCKET_OVERDUE;
        long days = ChronoUnit.DAYS.between(asOf, dueDate);
        if (days <= 7) return BUCKET_D0_7;
        if (days <= 14) return BUCKET_D8_14;
        if (days <= 30) return BUCKET_D15_30;
        if (days <= 60) return BUCKET_D31_60;
        if (days <= 90) return BUCKET_D61_90;
        return BUCKET_D90P;
    }

    /**
     * 基准日不能早于账套最早业务日：那之前的账龄/往来毫无意义，且会让「现金余额」变成 0 却仍有未结往来
     * （设计判据 10）。账套还没有任何凭证时不做限制。
     */
    private void requireNotBeforeBooks(LocalDate asOf) {
        FinVoucher earliest = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .orderByAsc(FinVoucher::getVoucherDate)
                .last("LIMIT 1"));
        if (earliest == null || earliest.getVoucherDate() == null) return;
        if (asOf.isBefore(earliest.getVoucherDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "预测基准日不能早于账套最早业务日期 " + earliest.getVoucherDate());
        }
    }

    private void fillNames(Map<Long, String> target, String type, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        partnerDirectory.orderedStream()
                .map(d -> d.load(type, ids))
                .filter(m -> m != null && !m.isEmpty())
                .findFirst()
                .orElse(Map.of())
                .forEach((id, ref) -> {
                    if (ref != null && ref.name() != null) target.put(id, ref.name());
                });
    }

    private static String idOf(Long id) {
        return id == null ? null : String.valueOf(id);
    }

    private static String fill(String type, String partyId, Map<Long, String> customers, Map<Long, String> suppliers) {
        if (partyId == null) return null;
        Long id;
        try {
            id = Long.valueOf(partyId);
        } catch (NumberFormatException e) {
            return partyId; // 已经是名称（票据实体自带名称）
        }
        String name = TYPE_AR.equals(type) ? customers.get(id) : suppliers.get(id);
        return name == null ? partyId : name;
    }

    private List<String> buildNotes(CashForecastView view, boolean withOverdue, int range) {
        List<String> notes = new ArrayList<>();
        notes.add("只覆盖已成立的债权债务（未结应收 / 未结应付 / 未动作票据）；工资、房租、税金等未开单支出不在内");
        notes.add("应收按账面未结金额计入，不做回收率加权；起点余额取总账现金及银行存款科目（is_cash）");
        if (view.getNoDueCount() > 0) {
            notes.add("有 " + view.getNoDueCount() + " 笔往来没有到期日（应收 " + money(view.getNoDueInflow())
                    + " / 应付 " + money(view.getNoDueOutflow()) + "），无法排期，未计入任何桶");
        }
        CashForecastBucket overdue = view.getBuckets().stream()
                .filter(b -> BUCKET_OVERDUE.equals(b.getBucketKey()))
                .findFirst().orElse(null);
        if (overdue != null && (overdue.getCountIn() > 0 || overdue.getCountOut() > 0)) {
            notes.add("逾期未收 " + money(overdue.getInflow()) + " / 逾期应付 " + money(overdue.getOutflow())
                    + (withOverdue ? "，已按账面金额计入累计（可关掉「含逾期」看保守口径）"
                    : "，已按你的选择排除在累计之外（桶内仍列出金额）"));
        }
        if (view.getPrepaidCount() > 0) {
            notes.add("已预付未核销 " + view.getPrepaidCount() + " 笔 " + money(view.getPrepaidOpen())
                    + "：钱已经付出去，不进未来流出，请自行确认是否还能收货/退款");
        }
        if (!view.getGaps().isEmpty()) {
            CashForecastView.CashGap first = view.getGaps().get(0);
            notes.add("最早资金缺口出现在「" + first.getBucketLabel() + "」桶（" + first.getFirstDueDate()
                    + " 起），缺口 " + money(first.getShortfall()));
        }
        if (view.isTruncated()) {
            notes.add("明细只展开到基准日后 " + range + " 天或前 " + ITEM_CAP + " 笔，汇总数字仍是全量");
        }
        return notes;
    }

    private static String money(BigDecimal v) {
        return scale(v).toPlainString();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return nz(v).setScale(2, RoundingMode.HALF_UP);
    }
}
