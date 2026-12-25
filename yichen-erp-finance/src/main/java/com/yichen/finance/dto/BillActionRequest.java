package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 票据动作请求（M79）：托收 / 贴现 / 背书 / 拒付四用一体，按动作取用其中字段。
 *
 * <ul>
 *   <li>托收：{@code actionDate}</li>
 *   <li>贴现：{@code actionDate} + {@code rate}（年贴现率，百分比数值；0 合法 = 无息贴现）</li>
 *   <li>背书：{@code actionDate} + {@code supplierId} + {@code payableId}</li>
 *   <li>拒付：{@code actionDate} + {@code reason}（必填 ≤200）</li>
 * </ul>
 */
@Data
public class BillActionRequest {

    /** 动作日：凭证日期取它，必须 ≥ 收票日且 ≤ 今天 */
    private LocalDate actionDate;

    /** 年贴现率，百分比数值（3.5 = 3.5%）；贴现专用 */
    private BigDecimal rate;

    /** 背书对象供应商；背书专用 */
    private Long supplierId;
    /** 被抵付的应付单；背书专用 */
    private Long payableId;

    /** 拒付原因；拒付专用 */
    private String reason;
}
