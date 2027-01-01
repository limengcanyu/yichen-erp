package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.PeriodCloseCheckView;
import com.yichen.finance.dto.PeriodStat;
import com.yichen.finance.dto.PeriodView;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinPeriodMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 会计期间关账：关掉的月份不允许再记账、冲销、按原日期重估（设计见 docs/period-close-design.md）。
 * <p>「无行 = 未关账」——不预生成未来期间，只记录被关掉的月份。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FinPeriodService {

    static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    /** 放行原因的字符下限：一个字「过」不算理由（设计 D4 / Q4） */
    public static final int FORCE_REASON_MIN = 4;

    private final FinPeriodMapper periodMapper;
    private final FinVoucherMapper voucherMapper;
    private final PeriodCloseChecklistService checklistService;

    // ---------------------------------------------------------------- 准入

    /**
     * 记账/冲销准入：目标日期所属期间已关账则拒绝。
     * 业务单据的凭证日期默认是「审核当天」，因此只有「关掉当月」或成本重估回填原日期才会撞上。
     */
    public void requireOpen(LocalDate voucherDate) {
        String period = periodOf(voucherDate);
        FinPeriod row = findByPeriod(period);
        if (row != null && "CLOSED".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + period + " 已关账，不能记账或冲销该期间的凭证");
        }
    }

    /**
     * 结转损益前置：只允许已关账的期间结账。
     * 与 {@link #requireOpen} 相反——关账是「业务不能再动」，结算是「账定下来之后再算」。
     */
    public FinPeriod requireClosed(String period, String message) {
        parsePeriod(period);
        FinPeriod row = findByPeriod(period);
        if (row == null || !"CLOSED".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, message);
        }
        return row;
    }

    /**
     * 逆向守卫：期间所属年度已做年度结转则拒绝该动作。
     * <p>年结凭证的金额是「4103 在该年度末的时点余额」的快照；一旦该年度还能改账（反关账）或
     * 还能重算损益（反结转损益），这个快照就静默失效了。所以逆向链路必须是
     * 反年结 → 反结转损益 → 反关账（见 docs/year-closing-design.md §2.7）。
     * <p>刻意直接查凭证表而不注入 YearClosingService——YearClosingService 已依赖本服务，
     * 反向注入就是构造环（AGENTS.md 坑 29）。
     */
    void requireYearNotClosed(String period, String action) {
        int year = Integer.parseInt(period.substring(0, 4));
        if (voucherMapper.countYearClosing(year) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    year + " 已年度结转，请先反年结 " + year + " 再" + action);
        }
    }

    public static String periodOf(LocalDate date) {
        return (date == null ? LocalDate.now() : date).format(PERIOD_FMT);
    }

    // ---------------------------------------------------------------- 查询

    /**
     * 期间列表：「近 12 个月 + 有凭证的月份 + 曾关过账的月份」三者的并集，倒序。
     * 统计一次 GROUP BY 取回，不做 N+1。
     */
    public List<PeriodView> list() {
        Map<String, PeriodStat> statMap = periodMapper.statByPeriod().stream()
                .collect(Collectors.toMap(PeriodStat::getPeriod, s -> s, (a, b) -> a));
        List<FinPeriod> rows = periodMapper.selectList(new LambdaQueryWrapper<>());
        Map<String, FinPeriod> rowMap = rows.stream()
                .collect(Collectors.toMap(FinPeriod::getPeriod, r -> r, (a, b) -> a));

        Set<String> periods = new LinkedHashSet<>();
        YearMonth current = YearMonth.now();
        for (int i = 0; i < 12; i++) {
            periods.add(current.minusMonths(i).format(PERIOD_FMT));
        }
        periods.addAll(statMap.keySet());
        periods.addAll(rowMap.keySet());

        // 结转状态：biz_type = PERIOD_CLOSING 的凭证，一期最多一张，按凭证日期归到期间
        Map<String, FinVoucher> closingMap = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING))
                .stream()
                .filter(v -> v.getVoucherDate() != null)
                .collect(Collectors.toMap(v -> periodOf(v.getVoucherDate()), v -> v, (a, b) -> a));

        String latestClosed = rows.stream()
                .filter(r -> "CLOSED".equals(r.getStatus()))
                .map(FinPeriod::getPeriod)
                .max(Comparator.naturalOrder())
                .orElse(null);

        List<PeriodView> list = new ArrayList<>(periods.size());
        for (String period : periods) {
            PeriodView v = new PeriodView();
            v.setPeriod(period);
            FinPeriod row = rowMap.get(period);
            v.setStatus(row == null ? "OPEN" : row.getStatus());
            PeriodStat stat = statMap.get(period);
            v.setVoucherCount(stat == null ? 0L : stat.getVoucherCount());
            v.setDebitTotal(stat == null ? BigDecimal.ZERO : stat.getDebitTotal());
            v.setCreditTotal(stat == null ? BigDecimal.ZERO : stat.getCreditTotal());
            if (row != null) {
                v.setClosedBy(row.getClosedBy());
                v.setClosedTime(row.getClosedTime());
                v.setReopenReason(row.getReopenReason());
                // 只有「当前已关账」才展示放行签名：反关后四列已被本次 close 清空，这里再判一次防止旧值误导
                if ("CLOSED".equals(row.getStatus())) {
                    v.setForceReason(row.getForceReason());
                    v.setForceBy(row.getForceBy());
                    v.setForceTime(row.getForceTime());
                }
            }
            v.setCanReopen("CLOSED".equals(v.getStatus()) && period.equals(latestClosed));
            FinVoucher closing = closingMap.get(period);
            if (closing != null) {
                v.setClosingStatus(closing.getStatus());
                v.setClosingVoucherNo(closing.getDocNo());
            }
            list.add(v);
        }
        list.sort(Comparator.comparing(PeriodView::getPeriod).reversed());
        return list;
    }

    // ---------------------------------------------------------------- 关 / 反关

    @Transactional
    public PeriodView close(String period, String remark) {
        return close(period, remark, false, null);
    }

    /**
     * 关账（M58 起带「关账前检查清单」）。
     *
     * <p>检查在<b>本事务内重跑</b>，不信任前端看到的旧清单：用户看完清单去倒杯水，回来点关账，
     * 中间完全可能有人提交了一张单（设计 D3）。</p>
     *
     * <ul>
     *   <li>有 BLOCK → 无论是否 force 都拒绝：账做错了没有签字放行的道理；</li>
     *   <li>有 WARN 且未 force → 拒绝，消息里点名是哪几项；</li>
     *   <li>有 WARN 且 force → 必须填原因（≥{@value #FORCE_REASON_MIN} 字），并把
     *       原因 / 放行人 / 放行时间 / 当时清单快照落到期间上（设计 D4）；</li>
     *   <li>全绿 → 正常关账，四个 force 字段一律清空（不能继承上次放行，见坑 16）。</li>
     * </ul>
     */
    @Transactional
    public PeriodView close(String period, String remark, boolean force, String forceReason) {
        YearMonth ym = parsePeriod(period);
        if (ym.isAfter(YearMonth.now())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "不能关闭未来期间：" + period);
        }

        PeriodCloseCheckView checks = checklistService.check(period);
        if (checks.getBlockCount() > 0) {
            PeriodCloseCheckItemView first = checks.getItems().stream()
                    .filter(i -> !i.isPassed() && "BLOCK".equals(i.getSeverity()))
                    .findFirst().orElse(null);
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + period + " 有 " + checks.getBlockCount() + " 项必须先修复才能关账："
                            + (first == null ? "" : first.getName() + "（" + first.getSummary() + "）"));
        }
        boolean forced = checks.getWarnCount() > 0;
        String reason = forceReason == null ? "" : forceReason.trim();
        if (forced) {
            if (!force) {
                String detail = checks.getItems().stream()
                        .filter(i -> !i.isPassed() && "WARN".equals(i.getSeverity()))
                        .limit(3)
                        .map(i -> i.getName() + "（" + i.getSummary() + "）")
                        .collect(java.util.stream.Collectors.joining("、"));
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "期间 " + period + " 有 " + checks.getWarnCount() + " 项关账例外：" + detail
                                + "；确认无误请填写放行原因后再次关账");
            }
            if (reason.length() < FORCE_REASON_MIN) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "放行关账例外必须填写原因（至少 " + FORCE_REASON_MIN + " 个字）");
            }
        }

        FinPeriod row = findByPeriod(period);
        if (row != null && "CLOSED".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "期间 " + period + " 已关账，请勿重复操作");
        }
        LocalDateTime now = LocalDateTime.now();
        Long uid = currentUserId();
        String snapshot = forced ? checklistService.snapshot(checks) : null;
        if (row == null) {
            row = new FinPeriod();
            row.setPeriod(period);
            row.setStatus("CLOSED");
            row.setClosedBy(uid);
            row.setClosedTime(now);
            row.setRemark(remark);
            row.setForceReason(forced ? reason : null);
            row.setForceBy(forced ? uid : null);
            row.setForceTime(forced ? now : null);
            row.setCheckSnapshot(snapshot);
            row.setUpdatedBy(uid);
            row.setUpdatedTime(now);
            periodMapper.insert(row);
        } else {
            // 反关账后再关：只改状态，保留 reopenReason 作为「曾经反关过」的痕迹
            row.setStatus("CLOSED");
            row.setClosedBy(uid);
            row.setClosedTime(now);
            if (StringUtils.hasText(remark)) {
                row.setRemark(remark);
            }
            row.setUpdatedBy(uid);
            row.setUpdatedTime(now);
            periodMapper.updateById(row);
        }
        // 四个 force 列显式写（含 null）：updateById 会跳过 null，反关账后重关必须能把上次的放行签名清掉（坑 16）
        // 实体必须传 null：update(entity, wrapper) 会把实体非空列和 wrapper 的 set 拼成两条赋值，
        // PG 直接报 multiple assignments to same column（M58 测试第一次跑就踩到）
        periodMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPeriod>()
                .eq(FinPeriod::getPeriod, period)
                .set(FinPeriod::getForceReason, forced ? reason : null)
                .set(FinPeriod::getForceBy, forced ? uid : null)
                .set(FinPeriod::getForceTime, forced ? now : null)
                .set(FinPeriod::getCheckSnapshot, snapshot)
                .set(FinPeriod::getUpdatedTime, now)
                .set(FinPeriod::getUpdatedBy, uid));
        log.info("会计期间关账：{} by user {} forced={} reason={}", period, uid, forced, forced ? reason : null);
        return list().stream().filter(v -> period.equals(v.getPeriod())).findFirst().orElse(null);
    }

    @Transactional
    public PeriodView reopen(String period, String reason) {
        if (!StringUtils.hasText(reason)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "反关账必须填写原因");
        }
        parsePeriod(period);
        FinPeriod row = findByPeriod(period);
        if (row == null || !"CLOSED".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "期间 " + period + " 未关账，无需反关账");
        }
        String latestClosed = periodMapper.selectList(new LambdaQueryWrapper<FinPeriod>()
                        .eq(FinPeriod::getStatus, "CLOSED")).stream()
                .map(FinPeriod::getPeriod)
                .max(Comparator.naturalOrder())
                .orElse(null);
        if (!period.equals(latestClosed)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只能反关最近一个已关期间（当前为 " + latestClosed + "），更早期间请依次反关");
        }
        // 逆向守卫：该年度已年度结转则必须先反年结——反关后改账会让 4103 时点余额与年结凭证金额脱节
        requireYearNotClosed(period, "反关账");
        LocalDateTime now = LocalDateTime.now();
        Long uid = currentUserId();
        row.setStatus("OPEN");
        row.setReopenedBy(uid);
        row.setReopenedTime(now);
        row.setReopenReason(reason);
        row.setUpdatedBy(uid);
        row.setUpdatedTime(now);
        periodMapper.updateById(row);
        log.info("会计期间反关账：{} by user {} reason={}", period, uid, reason);
        return list().stream().filter(v -> period.equals(v.getPeriod())).findFirst().orElse(null);
    }

    // ---------------------------------------------------------------- 内部

    public FinPeriod findByPeriod(String period) {
        return periodMapper.selectOne(new LambdaQueryWrapper<FinPeriod>()
                .eq(FinPeriod::getPeriod, period)
                .last("LIMIT 1"));
    }

    /**
     * 已关账期间集合（一次查询，供「批量补历史账」类场景在循环外判一次）。
     * <p>逐单调 {@link #requireOpen} 会为每个模板项查一次库；生产族一张单出两张凭证，
     * 批量补几十张就是上百次查询。需要「先判能不能落原期间」的地方用这个集合自己判。</p>
     */
    public Set<String> closedPeriods() {
        return periodMapper.selectList(new LambdaQueryWrapper<FinPeriod>()
                        .eq(FinPeriod::getStatus, "CLOSED")).stream()
                .map(FinPeriod::getPeriod)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private YearMonth parsePeriod(String period) {
        if (!StringUtils.hasText(period)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间不能为空");
        }
        try {
            return YearMonth.parse(period.trim(), PERIOD_FMT);
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式必须是 yyyy-MM：" + period);
        }
    }

    private Long currentUserId() {
        try {
            Object principal = SecurityContextHolder.getContext().getAuthentication() == null
                    ? null : SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            if (principal instanceof Long id) {
                return id;
            }
            if (principal instanceof String s && !s.isBlank() && !"anonymousUser".equals(s)) {
                return Long.parseLong(s);
            }
        } catch (Exception e) {
            log.debug("取当前用户失败：{}", e.getMessage());
        }
        return null;
    }
}
