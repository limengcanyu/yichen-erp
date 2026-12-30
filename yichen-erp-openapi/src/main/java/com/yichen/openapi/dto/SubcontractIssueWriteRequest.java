package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 开放平台委外发料请求（M119）：MES 按工序归集组件发料。
 *
 * <p>组件用 materialId 定位，不用 ERP 内部组件 id——跨系统传内部 id 会在单据重建后失配。
 * 同一物料在委外单里出现多行时，必须带 componentLineNo 指明是哪一行。</p>
 */
@Data
public class SubcontractIssueWriteRequest {

    private String idempotencyKey;
    /** 对方单号（M124）：MES 领料单号。落 pur_subcontract_issue.external_no，供 MES 按单号回填成本与对账 */
    private String externalNo;
    private LocalDate issueDate;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long materialId;
        /** 组件行号（同一物料多行时必填） */
        private Integer componentLineNo;
        private BigDecimal quantity;
        /** 批次号，空则 ERP 按 FIFO 跨批 */
        private String batchNo;
    }
}
