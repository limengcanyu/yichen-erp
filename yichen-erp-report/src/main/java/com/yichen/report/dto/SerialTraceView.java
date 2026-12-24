package com.yichen.report.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 序列号追溯视图（M65）：一条序列号从入库到出库的完整链路。
 *
 * <p>口径见 docs/serial-number-design.md D7——链路全部从 {@code inv_transaction} 派生，
 * 不建关系表；工单用料只给「同工单范围内」的关联，不做件级配比。</p>
 */
@Data
public class SerialTraceView {

    private String serialNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    /** 档案状态：IN_STOCK 在库 / SOLD 已售 / CONSUMED 已投料消耗 / SCRAPPED 报废 / RETURNED 已退 */
    private String status;
    private String statusName;
    /** 首次建档来源：PURCHASE / PRODUCTION / ADJUST / MANUAL */
    private String sourceType;
    private String sourceDocNo;
    private LocalDateTime firstInAt;
    /** 当前在库位置（可能多仓，正常一件只在一个仓） */
    private List<OnHand> onHand = new ArrayList<>();
    /** 时间线（按流水 id 升序） */
    private List<SerialTraceEvent> events = new ArrayList<>();
    /** 若来源或消耗方是工单，给同工单的用料清单（物料级，不做到件配比） */
    private List<SerialTraceComponent> workOrderComponents = new ArrayList<>();
    private String workOrderNo;

    @Data
    public static class OnHand {
        private Long warehouseId;
        private String warehouseName;
        private java.math.BigDecimal quantity;
    }
}
