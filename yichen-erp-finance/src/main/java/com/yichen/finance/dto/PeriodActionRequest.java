package com.yichen.finance.dto;

import lombok.Data;

/**
 * 关账/反关账请求体：close 用 remark，reopen 用 reason（必填）
 */
@Data
public class PeriodActionRequest {
    private String remark;
    private String reason;
}
