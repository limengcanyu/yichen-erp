package com.yichen.report.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.report.dto.WorkOrderBatch;
import com.yichen.report.dto.WorkOrderCostResponse;
import com.yichen.report.dto.WorkOrderCostRow;
import com.yichen.report.mapper.WorkOrderCostMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 工单成本表（M59-A，见 docs/production-cost-accounting-design.md）。
 *
 * <p>这张表是**纯查询**，不存自己的台账：成本分项落在完工入库流水上（V63），
 * 重估差额落在 {@code COST_ADJ} 流水上，报表把它们按工单加总。任何一处流水变了，报表立刻跟着变，
 * 不存在「报表与流水对不上」的可能（坑 62/78 的教训：能查就别存第二份）。
 *
 * <p>材料分项只认 MES 推过来的值，不自己按领料流水汇总——领料流水的 {@code biz_no} 是领料单号，
 * 按工单聚合根本对不上（设计文档 Q12）。
 */
@Service
@RequiredArgsConstructor
public class WorkOrderCostService {

    private static final int MAX_PAGE_SIZE = 200;

    private final WorkOrderCostMapper mapper;

    public WorkOrderCostResponse page(String period, String keyword, boolean onlyAbnormal,
                                      int pageNum, int pageSize) {
        int size = pageSize <= 0 ? 20 : Math.min(pageSize, MAX_PAGE_SIZE);
        int page = Math.max(pageNum, 1);
        LocalDateTime from = null;
        LocalDateTime to = null;
        if (period != null && !period.isBlank()) {
            YearMonth month = parsePeriod(period);
            from = month.atDay(1).atStartOfDay();
            to = month.plusMonths(1).atDay(1).atStartOfDay();
        }
        String kw = keyword == null || keyword.isBlank() ? null : keyword.trim();

        long total = mapper.countRows(from, to, kw, onlyAbnormal);
        List<WorkOrderCostMapper.WorkOrderRow> rows =
                mapper.selectRows(from, to, kw, onlyAbnormal, size, (page - 1) * size);

        Map<String, WorkOrderCostMapper.ReturnRow> returns = mapper.selectReturns(from, to).stream()
                .collect(Collectors.toMap(WorkOrderCostMapper.ReturnRow::getWorkOrderNo,
                        Function.identity(), (a, b) -> a));
        Map<String, WorkOrderCostMapper.AdjustRow> adjusts = mapper.selectAdjusts(from, to).stream()
                .collect(Collectors.toMap(WorkOrderCostMapper.AdjustRow::getWorkOrderNo,
                        Function.identity(), (a, b) -> a));

        List<WorkOrderCostRow> records = new ArrayList<>(rows.size());
        for (WorkOrderCostMapper.WorkOrderRow row : rows) {
            records.add(toView(row, returns.get(row.getWorkOrderNo()), adjusts.get(row.getWorkOrderNo())));
        }

        WorkOrderCostResponse response = new WorkOrderCostResponse();
        response.setPeriod(period);
        response.setTotal(total);
        response.setPageNum(page);
        response.setPageSize(size);
        response.setRecords(records);
        response.setSummary(summarize(records));
        return response;
    }

    /** 某工单的分批入库明细 */
    public List<WorkOrderBatch> batches(String workOrderNo) {
        if (workOrderNo == null || workOrderNo.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "工单号不能为空");
        }
        return mapper.selectBatches(workOrderNo.trim()).stream().map(row -> {
            WorkOrderBatch batch = new WorkOrderBatch();
            batch.setTransId(row.getTransId());
            batch.setBatchNo(row.getBatchNo());
            batch.setQuantity(row.getQuantity());
            batch.setCostAmount(row.getCostAmount());
            batch.setUnitCost(unitCost(row.getCostAmount(), row.getQuantity()));
            batch.setTransTime(row.getTransTime());
            return batch;
        }).toList();
    }

    private WorkOrderCostRow toView(WorkOrderCostMapper.WorkOrderRow row,
                                    WorkOrderCostMapper.ReturnRow ret,
                                    WorkOrderCostMapper.AdjustRow adj) {
        BigDecimal quantity = nz(row.getQuantity());
        BigDecimal booked = nz(row.getBookedCost());
        BigDecimal material = nz(row.getMaterialCost());
        BigDecimal labor = nz(row.getLaborCost());
        BigDecimal overhead = nz(row.getOverheadCost());
        BigDecimal adjust = adj == null ? BigDecimal.ZERO : nz(adj.getAmount());
        // 实际成本 = 入账金额 + 重估差额；入账金额已含单价四舍五入的尾差，所以不能用分项之和代替
        BigDecimal actual = booked.add(adjust);

        WorkOrderCostRow view = new WorkOrderCostRow();
        view.setWorkOrderNo(row.getWorkOrderNo());
        view.setMaterialId(row.getMaterialId());
        view.setMaterialCode(row.getMaterialCode());
        view.setMaterialName(row.getMaterialName());
        view.setQuantity(quantity);
        view.setMaterialCost(material);
        view.setLaborCost(labor);
        view.setOverheadCost(overhead);
        view.setLaborMinutes(row.getLaborMinutes());
        view.setRoundingDiff(booked.subtract(material.add(labor).add(overhead)));
        view.setAdjustAmount(adjust);
        view.setAdjustCount(adj == null || adj.getAdjustCount() == null ? 0 : adj.getAdjustCount());
        view.setActualCost(actual);
        view.setUnitCost(unitCost(actual, quantity));
        view.setReturnQty(ret == null ? BigDecimal.ZERO : nz(ret.getQuantity()));
        view.setReturnAmount(ret == null ? BigDecimal.ZERO : nz(ret.getAmount()));
        // 有分项过才谈得上「成本构成」；一行都没有就是没归集，页面显示「-」
        boolean missing = row.getComponentCount() == null || row.getComponentCount() == 0;
        view.setComponentMissing(missing);
        // 异常判据按「分项全 0 且有数量」——与设计文档 §5 一致，不看入账金额（暂估价通常非 0）
        view.setAbnormal(material.add(labor).add(overhead).signum() == 0
                && quantity.signum() > 0);
        view.setFirstTime(row.getFirstTime());
        view.setLastTime(row.getLastTime());
        return view;
    }

    /**
     * 合计取「当前筛选结果」：这张表回答的是「我现在看到的这批工单一共花了多少」，
     * 不是「全厂这个月花了多少」。与 M40 估值表刻意相反（那边要跟 1405 对账，必须全量），见坑 64。
     */
    private WorkOrderCostResponse.Summary summarize(List<WorkOrderCostRow> records) {
        WorkOrderCostResponse.Summary s = new WorkOrderCostResponse.Summary();
        s.setWorkOrderCount(records.size());
        s.setQuantity(sum(records, WorkOrderCostRow::getQuantity));
        s.setMaterialCost(sum(records, WorkOrderCostRow::getMaterialCost));
        s.setLaborCost(sum(records, WorkOrderCostRow::getLaborCost));
        s.setOverheadCost(sum(records, WorkOrderCostRow::getOverheadCost));
        s.setAdjustAmount(sum(records, WorkOrderCostRow::getAdjustAmount));
        s.setActualCost(sum(records, WorkOrderCostRow::getActualCost));
        s.setReturnAmount(sum(records, WorkOrderCostRow::getReturnAmount));
        s.setAbnormalCount((int) records.stream().filter(WorkOrderCostRow::isAbnormal).count());
        return s;
    }

    private static BigDecimal sum(List<WorkOrderCostRow> records,
                                  Function<WorkOrderCostRow, BigDecimal> getter) {
        return records.stream().map(getter).map(WorkOrderCostService::nz)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal unitCost(BigDecimal amount, BigDecimal quantity) {
        if (quantity == null || quantity.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return nz(amount).divide(quantity, 4, RoundingMode.HALF_UP);
    }

    private static YearMonth parsePeriod(String period) {
        try {
            return YearMonth.parse(period.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式必须是 yyyy-MM");
        }
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
