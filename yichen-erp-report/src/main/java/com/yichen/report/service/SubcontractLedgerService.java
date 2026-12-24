package com.yichen.report.service;

import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.service.FinanceService;
import com.yichen.report.dto.SubcontractLedgerResponse;
import com.yichen.report.dto.SubcontractLedgerRow;
import com.yichen.report.dto.SubcontractOutsideLine;
import com.yichen.report.dto.SubcontractOutsideResponse;
import com.yichen.report.dto.SubcontractOutsideRow;
import com.yichen.report.mapper.SubcontractMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 委外台账与在外物资余额（M61）：只读聚合，不起单据、不写库。
 *
 * <p>口径的唯一出处是 {@code docs/subcontracting-ledger-design.md} §3。金额公式必须与
 * {@code com.yichen.purchase.service.SubcontractService#buildView} 一致——测试用同一批造数双向断言（Q2）。
 */
@Service
@RequiredArgsConstructor
public class SubcontractLedgerService {

    /** 委托加工物资科目（V65 新增），对账口径就是它的余额。 */
    public static final String OUTSOURCED_MATERIAL_SUBJECT = "1408";

    /** 对账容差：按界面两位小数取 1 分钱，不是字段的 4 位（坑 42）。 */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private static final int MAX_PAGE_SIZE = 200;

    private final SubcontractMapper subcontractMapper;
    private final BaseSupplierMapper baseSupplierMapper;
    private final FinanceService financeService;

    /**
     * 委外台账：一行一单，合计<b>跟筛选</b>（回答「我现在看到的这批一共多少」，坑 64）。
     *
     * @param onlyOpen   只看在途（SUBMITTED / APPROVED）
     * @param hasOutside 只看还有在外料的单（含损耗残留与已关单残留）
     */
    public SubcontractLedgerResponse ledger(int pageNum, int pageSize, String keyword, Long supplierId,
                                            String status, LocalDate from, LocalDate to,
                                            boolean onlyOpen, boolean hasOutside) {
        int page = Math.max(pageNum, 1);
        int size = (pageSize < 1 || pageSize > MAX_PAGE_SIZE) ? MAX_PAGE_SIZE : pageSize;
        String kw = trimToNull(keyword);
        String st = trimToNull(status);

        SubcontractLedgerResponse resp = new SubcontractLedgerResponse();
        resp.setTotal(subcontractMapper.countLedger(kw, supplierId, st, from, to, onlyOpen, hasOutside));
        resp.setSummary(subcontractMapper.selectLedgerSummary(kw, supplierId, st, from, to, onlyOpen, hasOutside));
        if (resp.getTotal() == 0) {
            return resp;
        }

        List<SubcontractLedgerRow> rows = subcontractMapper.selectLedgerRows(
                kw, supplierId, st, from, to, onlyOpen, hasOutside, size, (page - 1) * size);
        fillSupplierNames(rows);
        LocalDate today = LocalDate.now();
        rows.forEach(r -> decorate(r, today));
        resp.setRecords(rows);
        return resp;
    }

    /**
     * 在外物资余额（按供应商）+ 1408 对账。
     *
     * <p>{@code filteredOutside} 跟筛选、{@code totalOutside} 全量——**对账只用 totalOutside**。
     *
     * @param asOf       截止日（含当天），默认今天；允许历史日期，不允许未来
     * @param supplierId 只列某供应商
     */
    public SubcontractOutsideResponse outside(LocalDate asOf, Long supplierId) {
        LocalDate date = asOf == null ? LocalDate.now() : asOf;
        requireNotFuture(date);

        List<SubcontractOutsideRow> all = subcontractMapper.selectOutsideBySupplier(date);
        Map<Long, String> names = supplierNames(all.stream().map(SubcontractOutsideRow::getSupplierId)
                .collect(Collectors.toList()));

        SubcontractOutsideResponse resp = new SubcontractOutsideResponse();
        resp.setTotalOutside(sum(all.stream().map(SubcontractOutsideRow::getOutsideAmount)
                .collect(Collectors.toList())));
        resp.setDocCount(all.stream().mapToLong(SubcontractOutsideRow::getDocCount).sum());
        resp.setAnySubcontract(subcontractMapper.countAny() > 0);

        List<SubcontractOutsideRow> shown = supplierId == null ? all
                : all.stream().filter(r -> supplierId.equals(r.getSupplierId())).collect(Collectors.toList());
        shown.forEach(r -> r.setSupplierName(names.getOrDefault(r.getSupplierId(), "ID:" + r.getSupplierId())));
        resp.setRows(shown);
        resp.setFilteredOutside(sum(shown.stream().map(SubcontractOutsideRow::getOutsideAmount)
                .collect(Collectors.toList())));

        BigDecimal glBalance = outsourcedMaterialBalance(date);
        resp.setGlBalance(glBalance);
        // 差额方向固定「总账 − 在外」：正数=账上多（料到齐了没转出/或有手工分录），负数=明细多
        BigDecimal variance = glBalance.subtract(resp.getTotalOutside());
        resp.setVariance(variance);
        resp.setBalanced(variance.abs().compareTo(TOLERANCE) < 0);
        resp.setReasons(reasons(resp));
        return resp;
    }

    /** 某供应商的在外明细（最多 200 行，最老的在前）。 */
    public List<SubcontractOutsideLine> outsideLines(Long supplierId, LocalDate asOf) {
        if (supplierId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定供应商");
        }
        LocalDate date = asOf == null ? LocalDate.now() : asOf;
        requireNotFuture(date);
        List<SubcontractOutsideLine> lines = subcontractMapper.selectOutsideLines(supplierId, date);
        lines.forEach(l -> l.setClosedWithOutside("CLOSED".equals(l.getStatus())));
        return lines;
    }

    private void requireNotFuture(LocalDate date) {
        if (date.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "截止日不能晚于今天");
        }
    }

    /**
     * 1408 截至 asOf 的余额（POSTED 凭证累计）。
     * <p>查不到该科目（老账套或没跑过 V65）返回 0 而不是抛错——报表页必须能开。
     */
    private BigDecimal outsourcedMaterialBalance(LocalDate asOf) {
        List<SubjectBalanceRow> rows = financeService.subjectBalance(null, asOf);
        return rows.stream()
                .filter(r -> OUTSOURCED_MATERIAL_SUBJECT.equals(r.getSubjectCode()))
                .map(SubjectBalanceRow::getBalance)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(BigDecimal.ZERO);
    }

    /**
     * 不平的三种可能原因（黄色提示，不是红条报警）。
     * <p>与 M52 间接法同一条线：差异是「账没分类清楚」的信号，页面要告诉用户往哪查。
     */
    private List<String> reasons(SubcontractOutsideResponse resp) {
        List<String> reasons = new ArrayList<>();
        if (resp.isBalanced()) {
            return reasons;
        }
        if (!resp.isAnySubcontract()) {
            reasons.add("系统里还没有任何委外单，1408 余额不是委外产生的（期初手录或手工凭证）");
            return reasons;
        }
        reasons.add("手工凭证动过 1408（不是委外发料 / 收货 / 退料产生的分录）");
        reasons.add("期初余额直接录过 1408，而没有录对应的委外单在外料");
        reasons.add("出现了委外发料 / 收货 / 退料以外的业务写入了 1408");
        return reasons;
    }

    /** 行级派生字段：在外金额、待收、损耗标记、在外天数。 */
    private void decorate(SubcontractLedgerRow r, LocalDate today) {
        BigDecimal pending = nz(r.getOrderedQty()).subtract(nz(r.getReceivedQty()));
        r.setPendingQty(pending.signum() < 0 ? BigDecimal.ZERO : pending);

        BigDecimal outside = nz(r.getIssuedAmount())
                .subtract(nz(r.getReceivedComponentAmount()))
                .subtract(nz(r.getReturnedAmount()));
        if (outside.signum() < 0) {
            outside = BigDecimal.ZERO;
        }
        r.setOutsideAmount(outside);
        // 收完了但料钱还挂着 = 损耗待处理（D5），与「还在生产中」区分开，否则每次都被当 bug 报
        r.setLossPending(pending.signum() <= 0 && outside.signum() > 0);
        r.setLossAmount(r.isLossPending() ? outside : BigDecimal.ZERO);
        r.setClosedWithOutside("CLOSED".equals(r.getStatus()) && outside.signum() > 0);

        LocalDate lastMove = r.getLastMoveDate() == null ? r.getSubcontractDate() : r.getLastMoveDate();
        r.setLastMoveDate(lastMove);
        r.setDaysOutside(daysBetween(lastMove, today));
    }

    private Integer daysBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            return null;
        }
        long d = ChronoUnit.DAYS.between(from, to);
        return d < 0 ? 0 : (int) d;
    }

    /**
     * 供应商名批量回填：不在 SQL 里跨模块 join。
     * <p>列表 / 详情 / 下钻三个出口都要过一遍——漏一个就出现「列表是名字、抽屉是 ID」（坑 58）。
     */
    private void fillSupplierNames(List<SubcontractLedgerRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Map<Long, String> names = supplierNames(rows.stream().map(SubcontractLedgerRow::getSupplierId)
                .collect(Collectors.toList()));
        rows.forEach(r -> r.setSupplierName(names.getOrDefault(r.getSupplierId(), "ID:" + r.getSupplierId())));
    }

    private Map<Long, String> supplierNames(List<Long> ids) {
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().collect(Collectors.toList());
        if (distinct.isEmpty()) {
            return new HashMap<>();
        }
        Map<Long, String> map = new HashMap<>();
        for (BaseSupplier s : baseSupplierMapper.selectBatchIds(distinct)) {
            map.put(s.getId(), s.getName());
        }
        return map;
    }

    private static BigDecimal sum(List<BigDecimal> values) {
        return values.stream().filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
