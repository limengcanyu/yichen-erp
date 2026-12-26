package com.yichen.report.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.report.dto.TransScopeResponse;
import com.yichen.report.dto.TransScopeRow;
import com.yichen.report.mapper.InventoryCostMapper;
import com.yichen.report.support.TransTypeScope;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 记账范围自检（M56，见 {@code docs/inventory-booked-scope-design.md} D5）。
 *
 * <p>回答三个问题：这段时间发生过哪些库存流水类型？每种类型该不该记总账？有没有「没登记过口径」的新类型？
 *
 * <p>口径是<b>流量</b>（`[from, to)`），与估值表的时点口径刻意不同参数——
 * 一个字段只表达一件事（AGENTS.md 坑 54）。
 */
@Service
@RequiredArgsConstructor
public class TransScopeService {

    /** 默认区间长度（天）：一个月足够看出「最近有没有新类型冒出来」 */
    private static final int DEFAULT_DAYS = 30;

    private final InventoryCostMapper costMapper;

    public TransScopeResponse scope(LocalDate from, LocalDate to, Long warehouseId) {
        LocalDate end = to == null ? LocalDate.now() : to;
        LocalDate start = from == null ? end.minusDays(DEFAULT_DAYS) : from;
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "开始日期不能晚于结束日期");
        }
        List<InventoryCostMapper.TransScopeAggRow> aggs =
                costMapper.selectTransScope(start.atStartOfDay(), end.plusDays(1).atStartOfDay(), warehouseId);

        List<TransScopeRow> rows = new ArrayList<>(aggs.size());
        Set<String> unknown = new LinkedHashSet<>();
        BigDecimal booked = BigDecimal.ZERO;
        BigDecimal neutral = BigDecimal.ZERO;
        BigDecimal finOnly = BigDecimal.ZERO;
        BigDecimal unbooked = BigDecimal.ZERO;

        for (InventoryCostMapper.TransScopeAggRow agg : aggs) {
            String type = agg.getTransType();
            String scope = TransTypeScope.scopeOf(type);
            boolean registered = TransTypeScope.registered(type);
            BigDecimal amount = agg.getAmount() == null ? BigDecimal.ZERO : agg.getAmount();

            TransScopeRow row = new TransScopeRow();
            row.setTransType(type);
            row.setTransTypeName(TransTypeScope.labelOf(type));
            row.setScope(scope);
            row.setRegistered(registered);
            row.setLineCount(agg.getLineCount());
            row.setQty(agg.getQty());
            row.setAmount(amount);
            rows.add(row);

            if (!registered) {
                unknown.add(type);
            }
            switch (scope) {
                case TransTypeScope.BOOKED -> booked = booked.add(amount);
                case TransTypeScope.NEUTRAL -> neutral = neutral.add(amount);
                // M89 第四桶：只进损益、不动存货。必须显式成一支——用 default 兜底会把它静默算成
                // 「应记未记」，报表于是天天说「有 752 没记账」，而它明明有凭证（设计 §9 局限 5）
                case TransTypeScope.FIN_ONLY -> finOnly = finOnly.add(amount);
                default -> unbooked = unbooked.add(amount);
            }
        }

        TransScopeResponse resp = new TransScopeResponse();
        resp.setFrom(start);
        resp.setTo(end);
        resp.setWarehouseId(warehouseId);
        resp.setRows(rows);
        resp.setBookedAmount(booked);
        resp.setNeutralAmount(neutral);
        resp.setFinOnlyAmount(finOnly);
        resp.setUnbookedAmount(unbooked);
        resp.setUnknownTypes(new ArrayList<>(unknown));
        // 带仓库过滤时中性一对必然被拆到两行，这里不给数字（设计 D6）
        resp.setNeutralNetCheck(warehouseId == null ? neutral : null);
        resp.setNote(note(warehouseId, unknown.isEmpty()));
        return resp;
    }

    private String note(Long warehouseId, boolean allRegistered) {
        StringBuilder sb = new StringBuilder();
        sb.append("口径四分：已记账（1405 有对应分录）/ 不记账（调拨与库存状态转移，成对 ±、净额恒 0）"
                + "/ 只进损益（有凭证但不动存货，如已发完批次的成本差异结转）/ 应记未记。");
        sb.append("未登记记账口径的新类型一律按「应记未记」处理，宁可见红不可静默隐藏。");
        if (warehouseId != null) {
            sb.append("当前按仓库过滤：调拨的一对腿分属两个仓库，本页中性净额不参与判定，请在全仓口径下核对。");
        }
        if (!allRegistered) {
            sb.append("另有未登记类型，请到 TransTypeScope 补齐口径与中文名。");
        }
        return sb.toString();
    }
}
