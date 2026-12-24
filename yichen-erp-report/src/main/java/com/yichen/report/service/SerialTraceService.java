package com.yichen.report.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.framework.config.TenantContext;
import com.yichen.report.dto.SerialSearchRow;
import com.yichen.report.dto.SerialTraceComponent;
import com.yichen.report.dto.SerialTraceEvent;
import com.yichen.report.dto.SerialTraceView;
import com.yichen.report.mapper.SerialTraceMapper;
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

    private static final String STATUS_IN_STOCK = "IN_STOCK";
    private static final String STATUS_SOLD = "SOLD";
    private static final String STATUS_CONSUMED = "CONSUMED";
    private static final String STATUS_SCRAPPED = "SCRAPPED";
    /** 走序列号处置单报废（M70）：与「普通出库」分开，否则追溯上「报废」和「卖掉了」长得一样 */
    private static final String STATUS_DISPOSED = "DISPOSED";
    private static final String STATUS_UNKNOWN = "UNKNOWN";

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
                .filter(e -> isProduction(e.getTransType()) && e.getBizId() != null)
                .findFirst().orElse(null);
        if (productionFlow == null) {
            productionFlow = events.stream()
                    .filter(e -> e.getBizId() != null && isIssue(e.getTransType()))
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

    private void deriveStatus(SerialTraceView view, List<SerialTraceEvent> events, BigDecimal onHandQty) {
        if (onHandQty != null && onHandQty.signum() > 0) {
            view.setStatus(STATUS_IN_STOCK);
            view.setStatusName("在库");
            return;
        }
        String last = events.isEmpty() ? null : events.get(events.size() - 1).getTransType();
        String status;
        String name;
        if ("SALE_OUT".equals(last)) {
            status = STATUS_SOLD;
            name = "已售出";
        } else if (isIssue(last)) {
            status = STATUS_CONSUMED;
            name = "已投料";
        } else if ("SERIAL_SCRAP".equals(last)) {
            status = STATUS_DISPOSED;
            name = "已报废";
        } else if ("CHECK_OUT".equals(last) || "OTHER_OUT".equals(last) || "PUR_RET".equals(last)) {
            status = STATUS_SCRAPPED;
            name = "已出库";
        } else {
            status = STATUS_UNKNOWN;
            name = "未知（无在库量也无出库记录）";
        }
        view.setStatus(status);
        view.setStatusName(name);
    }

    private boolean isProduction(String transType) {
        return "MES_IN".equals(transType) || "PROD_RECEIPT".equals(transType)
                || "SUBCON_IN".equals(transType);
    }

    private boolean isIssue(String transType) {
        return "MES_OUT".equals(transType) || "PROD_ISSUE".equals(transType)
                || "SUBCON_OUT".equals(transType);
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
