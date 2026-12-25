package com.yichen.finance.dto;

import lombok.Data;

/** 忽略流水行入参（M81）：原因必填，忽略是责任动作（D8） */
@Data
public class BankIgnoreRequest {
    private String reason;
}
