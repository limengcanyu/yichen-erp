package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;

/**
 * 应付票据动作请求（M80）：到期付款 / 退票两用一体。
 *
 * <ul>
 *   <li>付款：{@code actionDate}（付款日，允许早于到期日）</li>
 *   <li>退票：{@code actionDate} + {@code reason}（必填 ≤200）</li>
 * </ul>
 */
@Data
public class BillPayableActionRequest {

    /** 动作日：凭证日期取它，必须 ≥ 开票日且 ≤ 今天 */
    private LocalDate actionDate;

    /** 退票原因；退票专用 */
    private String reason;
}
