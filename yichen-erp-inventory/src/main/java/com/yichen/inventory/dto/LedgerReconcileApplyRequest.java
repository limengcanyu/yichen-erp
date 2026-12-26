package com.yichen.inventory.dto;

import lombok.Data;

import java.util.List;

/**
 * 执行纠正的请求（M88）。
 *
 * <p>{@code lineIds} 为空表示「纠正该核对单里所有可修行」；传了就只处理传入的那些行。
 * 不可修行（{@code fixable=false}）即使传进来也会被跳过。
 */
@Data
public class LedgerReconcileApplyRequest {
    private List<Long> lineIds;
}
