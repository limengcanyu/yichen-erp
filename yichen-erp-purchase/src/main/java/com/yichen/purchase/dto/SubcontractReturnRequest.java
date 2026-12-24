package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 委外退料请求（M60）：把没用完的组件退回仓库 */
@Data
public class SubcontractReturnRequest {

    private LocalDate returnDate;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long componentId;
        private BigDecimal quantity;
        private String batchNo;
    }
}
