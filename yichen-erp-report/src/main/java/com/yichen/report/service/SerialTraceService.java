package com.yichen.report.service;

import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.SerialRow;
import com.yichen.report.dto.SerialSearchPage;
import com.yichen.report.dto.SerialSearchRow;
import com.yichen.report.dto.SerialSummary;
import com.yichen.report.dto.SerialTraceComponent;
import com.yichen.report.dto.SerialTraceEvent;
import com.yichen.report.dto.SerialTraceView;
import com.yichen.report.mapper.SerialTraceMapper;
import com.yichen.report.support.SerialStatusDeriver;
import com.yichen.report.support.TransTypeScope;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * 序列号追溯（M65）。
 *
 * <p><b>链路全部从 {@code inv_transaction} 派生</b>（设计 D7）：不建关系表，
 * 因为工单的领料与完工共用同一个 {@code biz_id}，M41 记账时就依赖这个事实；
 * 再造一套「件级投入产出」需要 MES 报工级绑定，一期明确不做。</p>
 *
 * <p>状态（在库/已售/已投料/已报废）<b>不落库</b>，按「在库量 + 最后一条流水」派生（坑 63 的同一条原则）。</p>
 */
@Service
@RequiredArgsConstructor
public class SerialTraceService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    /** 上限 200：报表不需要更大的页，也挡住「手工改 URL 传 5000」 */
    private static final int MAX_PAGE_SIZE = 200;

    private static final java.util.Set<String> STATUSES = java.util.Set.of(
            SerialStatusDeriver.IN_STOCK, SerialStatusDeriver.SOLD, SerialStatusDeriver.CONSUMED,
            SerialStatusDeriver.DISPOSED, SerialStatusDeriver.SCRAPPED, SerialStatusDeriver.UNKNOWN);

    /** 检验结论取值与 {@code SerialService} 一致（NONE/PENDING 是「还没判」，PASSED/FAILED 是结论） */
    private static final java.util.Set<String> INSPECTIONS = java.util.Set.of(
            "NONE", "PENDING", "PASSED", "FAILED");

    private final SerialTraceMapper traceMapper;

    /** 正查：一个序列号的完整履历 */
    public SerialTraceView trace(String serialNo) {
        if (!StringUtils.hasText(serialNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号不能为空");
        }
        String no = serialNo.trim();
        Long tenantId = TenantContext.getTenantId();

        List<SerialTraceEvent> events = traceMapper.selectEvents(tenantId, no);
        List<SerialTraceView> archives = traceMapper.selectSerials(tenantId, no);
        if (events.isEmpty() && archives.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "序列号 " + no + " 没有档案也没有库存流水");
        }

        SerialTraceView view = archives.isEmpty() ? new SerialTraceView() : archives.get(0);
        view.setSerialNo(no);
        // 物料：档案优先，没有档案（历史批次串残留）时从流水反推
        if (view.getMaterialId() == null && !events.isEmpty()) {
            view.setMaterialId(events.get(0).getMaterialId());
        }
        if (view.getMaterialId() != null) {
            fillMaterial(view);
        }

        // 时间线：中文名 + 单位成本（成本金额 ÷ 数量，除尽为止）
        for (SerialTraceEvent event : events) {
            String label = TransTypeScope.labelOf(event.getTransType());
            event.setTransTypeName(label == null ? event.getTransType() : label);
            BigDecimal qty = event.getQuantity();
            event.setUnitCost(qty == null || qty.signum() == 0 || event.getCostAmount() == null
                    ? BigDecimal.ZERO
                    : event.getCostAmount().divide(qty, 4, RoundingMode.HALF_UP));
        }
        view.setEvents(events);

        // 在库位置
        List<SerialTraceView.OnHand> onHand = traceMapper.selectOnHand(tenantId, no);
        view.setOnHand(onHand);
        BigDecimal onHandQty = onHand.stream().map(SerialTraceView.OnHand::getQuantity)
                .filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);

        // 工单关联：取第一条「生产类」流水的 biz_id，给同工单用料清单
        SerialTraceEvent productionFlow = events.stream()
                .filter(e -> SerialStatusDeriver.isProduction(e.getTransType()) && e.getBizId() != null)
                .findFirst().orElse(null);
        if (productionFlow == null) {
            productionFlow = events.stream()
                    .filter(e -> e.getBizId() != null && SerialStatusDeriver.isIssue(e.getTransType()))
                    .findFirst().orElse(null);
        }
        if (productionFlow != null && productionFlow.getBizId() != null) {
            view.setWorkOrderNo(productionFlow.getBizNo());
            List<SerialTraceComponent> components =
                    traceMapper.selectWorkOrderComponents(tenantId, productionFlow.getBizId());
            view.setWorkOrderComponents(components);
        }

        // 状态派生
        deriveStatus(view, events, onHandQty);
        view.setFirstInAt(traceMapper.selectFirstInAt(tenantId, no));
        return view;
    }

    /** 反查：某客户买到的序列号清单 */
    public List<SerialSearchRow> searchByCustomer(Long customerId, String keyword, Integer limit) {
        if (customerId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不能为空");
        }
        int size = limit == null || limit <= 0 ? 100 : Math.min(limit, 500);
        return traceMapper.searchByCustomer(TenantContext.getTenantId(), customerId, keyword, size);
    }

    /**
     * 反查：按单据号（M71）。**不校验单据是否存在**——「单据不存在」与「单据里没有序列号件」
     * 对用户是同一句话，校验只会多一条错误路径（设计 Q3）。
     */
    public SerialSearchPage searchByDoc(String docNo, String status, String inspectionStatus,
                                        Integer pageNum, Integer pageSize) {
        if (!StringUtils.hasText(docNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单据号不能为空");
        }
        return query(docNo.trim(), null, null, status, inspectionStatus, pageNum, pageSize);
    }

    /** 反查：按物料 / 关键字（M71）。两者皆空直接拒——无条件的全表扫在真机无害、在生产是事故（D12） */
    public SerialSearchPage search(Long materialId, String keyword, String status, String inspectionStatus,
                                   Integer pageNum, Integer pageSize) {
        String kw = StringUtils.hasText(keyword) ? keyword.trim() : null;
        if (materialId == null && kw == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料与关键字至少填一个");
        }
        return query(null, materialId, kw, status, inspectionStatus, pageNum, pageSize);
    }

    private SerialSearchPage query(String docNo, Long materialId, String keyword, String status,
                                   String inspectionStatus, Integer pageNum, Integer pageSize) {
        String st = normalize(status, STATUSES, "状态只能是 "
                + String.join(" / ", STATUSES));
        String insp = normalize(inspectionStatus, INSPECTIONS, "检验结论只能是 "
                + String.join(" / ", INSPECTIONS));

        int size = pageSize == null || pageSize <= 0 ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);
        int page = pageNum == null || pageNum <= 0 ? 1 : pageNum;
        int offset = (page - 1) * size;

        Long tenantId = TenantContext.getTenantId();
        // 这三条 SQL 自带 tenant_id 条件，必须关掉租户拦截器：它们用了 WITH 公共表表达式，
        // 拦截器会给 CTE 名也拼 `tenant_id = ?`（`hit` 里没有这一列），语句直接跑不过。
        // 手写条件 + 关拦截，是本项目「报表裸 SQL」的既有做法（AGENTS.md 坑 3 的排查路径）。
        List<SerialRow> rows;
        SerialSummary summary;
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            // 两条维度共用同一个 mapper 签名：按单据时 docNo 非空（SQL 的 <choose> 走这一支），其余维度参数传 null
            rows = docNo != null
                    ? traceMapper.searchByDoc(tenantId, docNo, null, null, st, insp, offset, size)
                    : traceMapper.searchSerials(tenantId, null, materialId, keyword, st, insp, offset, size);
            summary = traceMapper.selectStatusSummary(tenantId, docNo, materialId, keyword, st, insp);
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
        for (SerialRow row : rows) {
            fillNames(row);
        }
        summary.setPageSize(size);

        SerialSearchPage result = new SerialSearchPage();
        result.setRows(rows);
        // total 取汇总查询的（全量、不受分页影响）；分页 SQL 里的 total_count 只作兜底校验
        result.setTotal(summary.getTotal());
        result.setSummary(summary);
        return result;
    }

    /** 空串→null；非空时必须在白名单里（拼错的状态会让用户看到一张空表还以为是没数据） */
    private String normalize(String value, java.util.Set<String> allowed, String message) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        String v = value.trim().toUpperCase();
        if (!allowed.contains(v)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, message);
        }
        return v;
    }

    /** 中文名与方向：中文名一律走 {@code TransTypeScope}（与时间线同一份表），查不到就回落原码 */
    private void fillNames(SerialRow row) {
        row.setStatusName(SerialStatusDeriver.nameOf(row.getStatus()));
        if (row.getLastTransType() != null) {
            String label = TransTypeScope.labelOf(row.getLastTransType());
            row.setLastTransTypeName(label == null ? row.getLastTransType() : label);
        }
        if (row.getDocTransType() != null) {
            String label = TransTypeScope.labelOf(row.getDocTransType());
            row.setDocTransTypeName(label == null ? row.getDocTransType() : label);
            // 方向按类型白名单，不看数量符号（坑 44：带符号金额再传方向会被翻两次）
            row.setDocDirection(SerialStatusDeriver.directionOf(row.getDocTransType()));
        }
    }

    private void deriveStatus(SerialTraceView view, List<SerialTraceEvent> events, BigDecimal onHandQty) {
        String last = events.isEmpty() ? null : events.get(events.size() - 1).getTransType();
        String status = SerialStatusDeriver.derive(onHandQty, last);
        view.setStatus(status);
        view.setStatusName(SerialStatusDeriver.nameOf(status));
    }

    private void fillMaterial(SerialTraceView view) {
        List<Map<String, Object>> rows = traceMapper.selectMaterial(view.getMaterialId());
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        view.setMaterialCode(row.get("code") == null ? null : String.valueOf(row.get("code")));
        view.setMaterialName(row.get("name") == null ? null : String.valueOf(row.get("name")));
    }
}
