package com.yichen.finance.dto;

import lombok.Data;

/**
 * 关账/反关账请求体：close 用 remark，reopen 用 reason（必填）
 * <p>M58 起 close 支持放行：有 WARN 级关账例外时 {@code force=true} + {@code forceReason}（≥4 字）。
 */
@Data
public class PeriodActionRequest {
    private String remark;
    private String reason;
    /** 确认放行关账例外（仅对 WARN 有效；有 BLOCK 时放行也不允许） */
    private Boolean force;
    /** 放行原因，必填且不少于 4 个字 */
    private String forceReason;
}
