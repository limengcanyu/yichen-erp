package com.yichen.report.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.math.BigDecimal;

/** 生产成本月结的异常项（M76，D9）：全部只提示，不阻断任何操作。 */
@Data
@AllArgsConstructor
public class ProductionCostAnomalyView {

    /** 见 ProductionCostSummaryService 的 ANOMALY_* 常量 */
    private String code;
    /** WARN / INFO */
    private String level;
    private String message;
    /** 与该异常相关的金额（没有金额时为 0） */
    private BigDecimal amount;

    public boolean isWarn() {
        return "WARN".equals(level);
    }
}
