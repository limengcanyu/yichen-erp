package com.yichen.sales.dto;

import lombok.Data;

import java.time.LocalDate;

/**
 * 信用放行单建单 / 改草稿请求（M103）。
 *
 * <p>四个金额快照由后端按当下敞口与额度计算，前端不许传（传了也忽略）——
 * 让前端算「超出多少」只会出现「页面显示超出 60、入库却是 40」的两套口径。</p>
 */
@Data
public class CreditReleaseSaveRequest {
    /** 建单必填；改草稿时忽略 */
    private Long orderId;
    /** 生效截止日（含当天）；为空 = 今天 +7 天 */
    private LocalDate validUntil;
    /** 申请理由（必填，≥ 4 字）：审批人据此判断「为什么这一单值得先发」 */
    private String reason;
    private String remark;
}
