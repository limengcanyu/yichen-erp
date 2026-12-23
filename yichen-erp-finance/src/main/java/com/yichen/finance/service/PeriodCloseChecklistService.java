package com.yichen.finance.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PeriodCloseCheck;
import com.yichen.common.spi.PeriodCloseCheckResult;
import com.yichen.finance.dto.PeriodCloseCheckItemView;
import com.yichen.finance.dto.PeriodCloseCheckView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 关账前检查清单的聚合器（M58）。
 *
 * <p>三个刻意的约束：</p>
 * <ol>
 *   <li><b>懒解析 SPI</b>：注入 {@code ObjectProvider<PeriodCloseCheck>}，第一次查清单时才
 *       {@code orderedStream()}。检查实现里可能间接依赖回来（report 的检查要注入 VoucherGapService，
 *       inventory 的要注入期初对账），构造期就解析会造构造环（AGENTS.md 坑 29）。</li>
 *   <li><b>多实现必须遍历</b>：{@code UNREVIEWED_DOC} 有三个模块各报一条，用
 *       {@code getIfAvailable()} 会抛 {@code NoUniqueBeanDefinitionException}（坑 53）。</li>
 *   <li><b>单个检查项抛异常 = 该项按失败处理</b>，其它项照跑。静默跳过正好会掩盖它本该抓的问题（设计 D2）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PeriodCloseChecklistService {

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ObjectProvider<PeriodCloseCheck> checks;

    /** 期间边界：{@code [月初, 下月 1 日)}（设计 D6） */
    public PeriodCloseCheckView check(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.plusMonths(1).atDay(1);

        // 按 code 归并实现（顺序稳定：LinkedHashMap + 各实现自带 order）
        Map<String, List<PeriodCloseCheck>> byCode = new LinkedHashMap<>();
        checks.orderedStream().forEach(c -> {
            if (c == null || !StringUtils.hasText(c.code())) {
                return;
            }
            byCode.computeIfAbsent(c.code(), k -> new ArrayList<>()).add(c);
        });

        List<PeriodCloseCheckItemView> items = new ArrayList<>(byCode.size());
        byCode.forEach((code, impls) -> items.add(merge(code, impls, period, from, to)));
        items.sort(Comparator.comparingInt((PeriodCloseCheckItemView i) -> "BLOCK".equals(i.getSeverity()) ? 0 : 1)
                .thenComparingInt(PeriodCloseCheckItemView::getOrder)
                .thenComparing(PeriodCloseCheckItemView::getCode));

        int blockCount = (int) items.stream().filter(i -> !i.isPassed() && "BLOCK".equals(i.getSeverity())).count();
        int warnCount = (int) items.stream().filter(i -> !i.isPassed() && "WARN".equals(i.getSeverity())).count();

        PeriodCloseCheckView view = new PeriodCloseCheckView();
        view.setPeriod(period);
        view.setFrom(from);
        view.setTo(to);
        view.setCheckable(PeriodCloseCheck.ALL_CODES.size());
        view.setChecked(items.size());
        view.setMissingCodes(PeriodCloseCheck.ALL_CODES.stream()
                .filter(code -> !byCode.containsKey(code))
                .collect(Collectors.toList()));
        view.setBlockCount(blockCount);
        view.setWarnCount(warnCount);
        view.setCanClose(blockCount == 0);
        view.setNeedForce(warnCount > 0);
        view.setItems(items);
        view.setNote(note(view));
        return view;
    }

    /** 放行快照：审计要看的是「他当时看到的是什么」，不是「现在是什么」（设计 D4） */
    public String snapshot(PeriodCloseCheckView view) {
        List<Map<String, Object>> rows = new ArrayList<>(view.getItems().size());
        for (PeriodCloseCheckItemView item : view.getItems()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", item.getCode());
            row.put("severity", item.getSeverity());
            row.put("passed", item.isPassed());
            row.put("count", item.getCount());
            row.put("amount", item.getAmount());
            row.put("summary", item.getSummary());
            rows.add(row);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("period", view.getPeriod());
        root.put("blockCount", view.getBlockCount());
        root.put("warnCount", view.getWarnCount());
        root.put("missingCodes", view.getMissingCodes());
        root.put("items", rows);
        try {
            return JSON.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            // 快照写不出来不能挡住关账本身，但要留日志（内容是自己的 Map，正常不会失败）
            log.warn("关账检查快照序列化失败：{}", e.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- 内部

    private PeriodCloseCheckItemView merge(String code, List<PeriodCloseCheck> impls,
                                           String period, LocalDate from, LocalDate to) {
        PeriodCloseCheck first = impls.get(0);
        boolean block = impls.stream().anyMatch(c -> c.severity() == PeriodCloseCheck.Severity.BLOCK);
        List<PeriodCloseCheckResult> results = new ArrayList<>(impls.size());
        for (PeriodCloseCheck impl : impls) {
            try {
                PeriodCloseCheckResult r = impl.check(period, from, to);
                results.add(r == null ? PeriodCloseCheckResult.error(impl.module() + " 未返回结果") : r);
            } catch (Exception e) {
                log.error("关账检查项 {}（{}）执行失败：{}", code, impl.module(), e.getMessage(), e);
                results.add(PeriodCloseCheckResult.error(impl.module() + "：" + e.getMessage()));
            }
        }

        boolean passed = results.stream().allMatch(PeriodCloseCheckResult::isPassed);
        int count = results.stream().mapToInt(PeriodCloseCheckResult::getCount).sum();
        BigDecimal amount = results.stream()
                .map(PeriodCloseCheckResult::getAmount)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean anyAmount = results.stream().anyMatch(r -> r.getAmount() != null);
        String error = results.stream()
                .map(PeriodCloseCheckResult::getError)
                .filter(StringUtils::hasText)
                .findFirst().orElse(null);

        List<PeriodCloseCheckResult.Item> items = new ArrayList<>();
        for (PeriodCloseCheckResult r : results) {
            items.addAll(r.getItems());
        }

        PeriodCloseCheckItemView item = new PeriodCloseCheckItemView();
        item.setCode(code);
        item.setName(impls.stream().map(PeriodCloseCheck::name)
                .filter(StringUtils::hasText).findFirst().orElse(code));
        item.setModule(impls.stream().map(PeriodCloseCheck::module)
                .filter(StringUtils::hasText).distinct().collect(Collectors.joining("/")));
        item.setSeverity(block ? "BLOCK" : "WARN");
        item.setPassed(passed);
        item.setSummary(summaryOf(results, passed));
        item.setAmount(anyAmount ? amount : null);
        item.setCount(count);
        item.setError(error);
        item.setOrder(impls.stream().mapToInt(PeriodCloseCheck::order).min().orElse(100));
        if (items.size() > PeriodCloseCheckResult.MAX_ITEMS) {
            item.setItems(new ArrayList<>(items.subList(0, PeriodCloseCheckResult.MAX_ITEMS)));
            item.setTruncated(true);
        } else {
            item.setItems(items);
            item.setTruncated(results.stream().anyMatch(PeriodCloseCheckResult::isTruncated));
        }
        return item;
    }

    private String summaryOf(List<PeriodCloseCheckResult> results, boolean passed) {
        if (passed) {
            return "无";
        }
        Set<String> parts = new LinkedHashSet<>();
        for (PeriodCloseCheckResult r : results) {
            if (!r.isPassed() && StringUtils.hasText(r.getSummary())) {
                parts.add(r.getSummary());
            }
        }
        return parts.isEmpty() ? "未通过" : String.join("；", parts);
    }

    private String note(PeriodCloseCheckView view) {
        StringBuilder sb = new StringBuilder();
        sb.append("BLOCK 必须先修复才能关账（账做错了没有签字放行的道理）；WARN 允许放行，但要填原因，")
                .append("放行原因、放行人、放行时间与当时的清单快照都会留存到期间上。");
        sb.append("关账时服务端会在同一事务里重跑这份清单，不信任页面上看到的旧结果。");
        if (!view.getMissingCodes().isEmpty()) {
            sb.append("本次未执行：").append(String.join("、", view.getMissingCodes()))
                    .append("（对应模块未提供检查实现，这几项等于没查）。");
        }
        return sb.toString();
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
}
