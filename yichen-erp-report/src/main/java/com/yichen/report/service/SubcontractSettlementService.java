package com.yichen.report.service;

import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.service.ArapService;
import com.yichen.purchase.support.PaymentTerms;
import com.yichen.report.dto.SubcontractOrphanPayable;
import com.yichen.report.dto.SubcontractSettlementCheck;
import com.yichen.report.dto.SubcontractSettlementLine;
import com.yichen.report.dto.SubcontractSettlementResponse;
import com.yichen.report.dto.SubcontractSettlementRow;
import com.yichen.report.dto.SubcontractSettlementTotals;
import com.yichen.report.mapper.SubcontractSettlementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 委外加工费结算（M62）：只读，不起单据、不写库。
 *
 * <p>口径唯一出处 {@code docs/subcontract-settlement-design.md} §3。六条最容易被改坏的：
 * <ol>
 *   <li><b>应计 = Σ 收货单 processing_amount</b>，不是应付金额——应付被手工改过时，
 *       差额要由体检暴露，不能让「未付」跟着漂（否则「已付超过应计」永远不出现）。</li>
 *   <li><b>已付靠核销流水重放</b>（{@link ArapService#settledMap}），不读 {@code settled_amount}（坑 63）。</li>
 *   <li><b>已开票靠发票表重放</b>（{@link ArapService#invoicedMap}，M63），不读 {@code invoiced_amount}；
 *       已开票与已付是两条线，没有包含关系。</li>
 *   <li>核销重放只有一份实现，本服务不写 SQL——两处判「作废日期」必然漂（M52 同款教训）。</li>
 *   <li>到期日优先取应付 {@code due_date}，为空才按「收货日 + 供应商账期」推算并标 {@code estimatedDue}。</li>
 *   <li>合计跟筛选（页面自证），不跟总账对（坑 64）。</li>
 *   <li>体检三项<b>只报单笔异常</b>，不报「合计差」——合计恒等，差额没有诊断价值（§8-Q5）。</li>
 * </ol>
 *
 * <p>取数刻意<b>不分页、不按供应商下推 SQL</b>：委外收货单在中小制造是几十到几百行的量级，
 * 一次全取到内存再归集，比「按供应商查一次 + 体检再查一次全量」简单得多，也避免两套取数条件漂移。
 */
@Service
@RequiredArgsConstructor
public class SubcontractSettlementService {

    /** 金额比较容差：按界面两位小数取 1 分钱，不是字段 4 位（坑 42）。 */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    /** 体检列表最多列几个单号：再多页面也读不完，计数仍是全量。 */
    private static final int CHECK_SAMPLE = 10;

    private final SubcontractSettlementMapper settlementMapper;
    private final ArapService arapService;
    private final BaseSupplierMapper supplierMapper;
    private final PaymentTerms paymentTerms;

    /**
     * 按供应商汇总加工费结算。
     *
     * @param asOf       截止日（含当天），默认今天；允许历史日期，不允许未来
     * @param supplierId 只看某供应商
     * @param onlyUnpaid 只看还有未付（或已付超过应计，即未付≠0）的供应商
     */
    @Transactional(readOnly = true)
    public SubcontractSettlementResponse summary(LocalDate asOf, Long supplierId, Boolean onlyUnpaid) {
        LocalDate day = normalizeAsOf(asOf);
        List<SubcontractSettlementLine> all = decorate(day);

        SubcontractSettlementResponse resp = new SubcontractSettlementResponse();
        resp.setAsOf(day);
        resp.setCheck(check(all, day));

        List<SubcontractSettlementRow> rows = aggregate(all);
        if (supplierId != null) {
            rows.removeIf(r -> !supplierId.equals(r.getSupplierId()));
        }
        if (Boolean.TRUE.equals(onlyUnpaid)) {
            rows.removeIf(r -> r.getUnpaidAmount().signum() == 0);
        }
        // 排序沿用 M62「未付降序 → 逾期天数降序 → 名称」，不按未开票排——
        // 用户进这一页先看「还欠多少钱」，票是第二层信息（M63 D6）
        rows.sort(Comparator.comparing(SubcontractSettlementRow::getUnpaidAmount).reversed()
                .thenComparing(Comparator.comparingInt(SubcontractSettlementRow::getMaxOverdueDays).reversed())
                .thenComparing(r -> r.getSupplierName() == null ? "" : r.getSupplierName()));
        resp.setRows(rows);
        resp.setTotal(totals(rows));
        return resp;
    }

    /**
     * 某供应商的收货单明细（下钻）。
     *
     * <p>排序：到期日升序、无到期日的排最后——催款先看最该付的（D10）。
     */
    @Transactional(readOnly = true)
    public List<SubcontractSettlementLine> lines(Long supplierId, LocalDate asOf) {
        if (supplierId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定供应商");
        }
        LocalDate day = normalizeAsOf(asOf);
        return decorate(day).stream()
                .filter(l -> supplierId.equals(l.getSupplierId()))
                .sorted(Comparator.comparing(SubcontractSettlementLine::getDueDate,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(SubcontractSettlementLine::getReceiptNo,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    // ------------------------------------------------------------------ 取数 + 派生

    /**
     * 取数并补齐派生字段：已付（重放）、到期日（含推算）、未付、逾期、两项单笔体检标记。
     */
    private List<SubcontractSettlementLine> decorate(LocalDate asOf) {
        List<SubcontractSettlementLine> lines = settlementMapper.selectLines(asOf);
        if (lines.isEmpty()) {
            return lines;
        }
        List<Long> payableIds = lines.stream().map(SubcontractSettlementLine::getPayableFoundId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, BigDecimal> settledMap = arapService.settledMap("PAY", payableIds, asOf);
        Map<Long, BigDecimal> invoicedMap = arapService.invoicedMap(payableIds, asOf);

        Map<Long, String> names = supplierNames(lines);
        // 账期按供应商缓存：一张单一个供应商，逐行查库会打出几百条 selectById
        Map<Long, Integer> creditDays = new HashMap<>();

        for (SubcontractSettlementLine l : lines) {
            BigDecimal processing = nz(l.getProcessingAmount());
            l.setSupplierName(names.getOrDefault(l.getSupplierId(), "ID:" + l.getSupplierId()));
            l.setMissingPayable(processing.signum() > 0 && l.getPayableFoundId() == null);

            BigDecimal settled = l.getPayableFoundId() == null ? BigDecimal.ZERO
                    : settledMap.getOrDefault(l.getPayableFoundId(), BigDecimal.ZERO);
            l.setSettledAmount(settled);
            l.setUnpaidAmount(processing.subtract(settled));

            BigDecimal invoiced = l.getPayableFoundId() == null ? BigDecimal.ZERO
                    : invoicedMap.getOrDefault(l.getPayableFoundId(), BigDecimal.ZERO);
            l.setInvoicedAmount(invoiced);
            l.setUninvoicedAmount(processing.subtract(invoiced));

            // 到期日：先取应付上的列；为空才推算（历史数据由 M60 生成，没写 due_date）
            if (l.getDueDate() == null && l.getReceiptDate() != null) {
                int days = creditDays.computeIfAbsent(l.getSupplierId(), paymentTerms::creditDays);
                l.setDueDate(l.getReceiptDate().plusDays(days));
                l.setEstimatedDue(true);
            }
            LocalDate due = l.getDueDate();
            l.setOverdueDays(due == null || l.getUnpaidAmount().signum() <= 0 ? null
                    : (int) ChronoUnit.DAYS.between(due, asOf));

            l.setAmountMismatch(l.getPayableFoundId() != null
                    && nz(l.getPayableAmount()).subtract(processing).abs().compareTo(TOLERANCE) > 0);
            // 项四：应付上的当前已开票额 vs 发票表重放的净额（两个口径对不上就是账脏，M63）
            l.setInvoicedMismatch(l.getPayableFoundId() != null
                    && nz(l.getPayableInvoicedAmount()).subtract(invoiced).abs().compareTo(TOLERANCE) > 0);
        }
        return lines;
    }

    /** 供应商 id → 名称；已软删的查不到，前端回退显示 {@code ID:xxx}（不 500）。 */
    private Map<Long, String> supplierNames(List<SubcontractSettlementLine> lines) {
        List<Long> ids = lines.stream().map(SubcontractSettlementLine::getSupplierId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> map = new HashMap<>();
        if (ids.isEmpty()) {
            return map;
        }
        for (BaseSupplier s : supplierMapper.selectBatchIds(ids)) {
            map.put(s.getId(), s.getName());
        }
        return map;
    }

    // ------------------------------------------------------------------ 归集

    private List<SubcontractSettlementRow> aggregate(List<SubcontractSettlementLine> lines) {
        Map<Long, SubcontractSettlementRow> agg = new LinkedHashMap<>();
        for (SubcontractSettlementLine l : lines) {
            if (l.getSupplierId() == null) {
                continue;
            }
            BigDecimal processing = nz(l.getProcessingAmount());
            // 加工费 0 且无应付的收货单（如免费返工）不撑出一行全 0 的供应商（真机 SCR202612-007 就是这种）
            if (processing.signum() == 0 && nz(l.getSettledAmount()).signum() == 0
                    && !l.isMissingPayable() && !l.isAmountMismatch()) {
                continue;
            }
            SubcontractSettlementRow r = agg.computeIfAbsent(l.getSupplierId(), k -> {
                SubcontractSettlementRow row = new SubcontractSettlementRow();
                row.setSupplierId(k);
                row.setSupplierName(l.getSupplierName());
                return row;
            });
            if (processing.signum() > 0) {
                r.setDocCount(r.getDocCount() + 1);
                r.setAccruedAmount(r.getAccruedAmount().add(processing));
            }
            r.setSettledAmount(r.getSettledAmount().add(nz(l.getSettledAmount())));
            r.setInvoicedAmount(r.getInvoicedAmount().add(nz(l.getInvoicedAmount())));
            r.setUninvoicedAmount(r.getUninvoicedAmount().add(nz(l.getUninvoicedAmount())));
            r.setUnpaidAmount(r.getUnpaidAmount().add(nz(l.getUnpaidAmount())));

            // 最早到期日按「还有未付的单」取最小到期日，与是否逾期无关
            // （真机踩到：只在逾期分支里设，未逾期的供应商整列空白，用户看不出哪天该付）
            LocalDate due = l.getDueDate();
            if (due != null && nz(l.getUnpaidAmount()).signum() > 0
                    && (r.getEarliestDueDate() == null || due.isBefore(r.getEarliestDueDate()))) {
                r.setEarliestDueDate(due);
            }

            // 逾期只算「未付 > 0 且已过到期日」，不把多付的单算成负逾期
            if (l.getOverdueDays() != null && l.getOverdueDays() > 0 && nz(l.getUnpaidAmount()).signum() > 0) {
                r.setOverdueAmount(r.getOverdueAmount().add(nz(l.getUnpaidAmount())));
                r.setMaxOverdueDays(Math.max(r.getMaxOverdueDays(), l.getOverdueDays()));
            }
            if (l.isMissingPayable() || l.isAmountMismatch() || l.isInvoicedMismatch()) {
                r.setProblemCount(r.getProblemCount() + 1);
            }
        }
        return new ArrayList<>(agg.values());
    }

    private SubcontractSettlementTotals totals(List<SubcontractSettlementRow> rows) {
        SubcontractSettlementTotals t = new SubcontractSettlementTotals();
        for (SubcontractSettlementRow r : rows) {
            t.setSupplierCount(t.getSupplierCount() + 1);
            t.setDocCount(t.getDocCount() + r.getDocCount());
            t.setAccruedAmount(t.getAccruedAmount().add(r.getAccruedAmount()));
            t.setSettledAmount(t.getSettledAmount().add(r.getSettledAmount()));
            t.setInvoicedAmount(t.getInvoicedAmount().add(r.getInvoicedAmount()));
            t.setUninvoicedAmount(t.getUninvoicedAmount().add(r.getUninvoicedAmount()));
            t.setUnpaidAmount(t.getUnpaidAmount().add(r.getUnpaidAmount()));
            t.setOverdueAmount(t.getOverdueAmount().add(r.getOverdueAmount()));
            if (r.getOverdueAmount().signum() > 0) {
                t.setOverdueSupplierCount(t.getOverdueSupplierCount() + 1);
            }
        }
        return t;
    }

    // ------------------------------------------------------------------ 体检

    private SubcontractSettlementCheck check(List<SubcontractSettlementLine> lines, LocalDate asOf) {
        SubcontractSettlementCheck c = new SubcontractSettlementCheck();

        for (SubcontractSettlementLine l : lines) {
            if (l.isMissingPayable()) {
                c.setReceiptWithoutPayableCount(c.getReceiptWithoutPayableCount() + 1);
                sample(c.getReceiptWithoutPayable(), l.getReceiptNo());
            }
            if (l.isAmountMismatch()) {
                c.setAmountMismatchCount(c.getAmountMismatchCount() + 1);
                sample(c.getAmountMismatch(), l.getReceiptNo() + "（应付 ¥"
                        + trim(nz(l.getPayableAmount())) + " / 加工费 ¥" + trim(nz(l.getProcessingAmount())) + "）");
            }
            if (l.isInvoicedMismatch()) {
                c.setInvoicedMismatchCount(c.getInvoicedMismatchCount() + 1);
                sample(c.getInvoicedMismatch(), l.getPayableNo() + "（应付记 ¥"
                        + trim(nz(l.getPayableInvoicedAmount())) + " / 发票净额 ¥"
                        + trim(nz(l.getInvoicedAmount())) + "）");
            }
        }

        // 项二必须单独查：这些应付的收货单根本不在上面的结果集里
        List<SubcontractOrphanPayable> orphans = settlementMapper.selectOrphanPayables(asOf);
        c.setPayableWithoutReceiptCount(orphans.size());
        orphans.forEach(o -> sample(c.getPayableWithoutReceipt(), o.getPayableNo()));

        c.setHealthy(c.getReceiptWithoutPayableCount() == 0
                && c.getPayableWithoutReceiptCount() == 0
                && c.getAmountMismatchCount() == 0
                && c.getInvoicedMismatchCount() == 0);
        return c;
    }

    private static void sample(List<String> bucket, String text) {
        if (bucket.size() < CHECK_SAMPLE) {
            bucket.add(text);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static LocalDate normalizeAsOf(LocalDate asOf) {
        LocalDate day = asOf == null ? LocalDate.now() : asOf;
        if (day.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "截止日不能晚于今天");
        }
        return day;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String trim(BigDecimal v) {
        return v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }
}
