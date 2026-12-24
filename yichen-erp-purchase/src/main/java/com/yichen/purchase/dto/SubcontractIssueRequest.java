package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 委外发料请求（M60）：一次发料可跨多个组件行，batchNo 为空按 FIFO 自动跨批 */
@Data
public class SubcontractIssueRequest {

    private LocalDate issueDate;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long componentId;
        private BigDecimal quantity;
        private String batchNo;
        /** 序列号清单（M65）：组件按序列号管理时必填，个数必须等于 quantity */
        private String serialNos;
    }
}
