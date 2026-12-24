package com.yichen.finance.dto;

import com.yichen.finance.entity.FinPrepayment;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 预付单详情：单据本体 + 冲抵记录 + 可用余额 */
@Data
public class PrepaymentView {
    private FinPrepayment prepayment;
    private BigDecimal unappliedAmount;
    /** 已冲抵合计（含已作废的会扣掉：按有效记录求和） */
    private BigDecimal appliedAmount;
    private List<PrepaymentAppliedLine> applied;
    /** 该供应商当前未结应付（供冲抵弹窗选择，最多 50 张；不含已结清） */
    private List<PayableOption> payables;
    /** 作废受阻原因（已冲抵时由服务端给出可读提示，前端直接展示） */
    private String voidBlockedReason;

    @Data
    public static class PayableOption {
        private Long id;
        private String docNo;
        private String bizType;
        private String sourceNo;
        private BigDecimal amount;
        private BigDecimal settledAmount;
        private BigDecimal unpaidAmount;
    }
}
