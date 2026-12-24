package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 登记预付款（M64） */
@Data
public class PrepaymentSaveRequest {
    private Long supplierId;
    private LocalDate prepayDate;
    private BigDecimal amount;
    /** 付款方式 CASH / BANK（与核销同一套字典）；决定贷记 1001 还是 1002 */
    private String method;
    /** 可选来源单据：SUBCONTRACT（委外单），只做追溯，不约束冲抵对象 */
    private String bizType;
    private Long bizId;
    /** 冗余来源单号，前端从委外单带过来 */
    private String bizNo;
    private String remark;
}
