package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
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

    private final FinPeriodMapper periodMapper;
    private final FinVoucherMapper voucherMapper;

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
        YearMonth ym = parsePeriod(period);
        if (ym.isAfter(YearMonth.now())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "不能关闭未来期间：" + period);
        }
        List<String> unbalanced = periodMapper.selectUnbalancedDocNos(period);
        if (!unbalanced.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + period + " 存在借贷不平衡凭证，不能关账：" + String.join(",", unbalanced));
        }
        FinPeriod row = findByPeriod(period);
        if (row != null && "CLOSED".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "期间 " + period + " 已关账，请勿重复操作");
        }
        LocalDateTime now = LocalDateTime.now();
        Long uid = currentUserId();
        if (row == null) {
            row = new FinPeriod();
            row.setPeriod(period);
            row.setStatus("CLOSED");
            row.setClosedBy(uid);
            row.setClosedTime(now);
            row.setRemark(remark);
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
        log.info("会计期间关账：{} by user {}", period, uid);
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
