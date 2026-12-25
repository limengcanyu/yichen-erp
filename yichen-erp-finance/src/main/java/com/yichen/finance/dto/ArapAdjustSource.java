package com.yichen.finance.dto;

import java.time.LocalDate;

/**
 * 冲减来源单据信息（M83）：让 {@code ArapService#reduceReceivable / #reducePayable}
 * 在改小原单金额的同时，把这次冲减记进 {@code fin_arap_adjust}。
 *
 * <p>为什么必须由调用方传（{@code docs/arap-statement-design.md} §6.1）：原方法签名只有
 * 「原单 bizType/bizId + 金额 + 一句自然语言 remark」，退货单的 id、单号、业务日期全在调用方手里。
 * 若改成解析 remark，日期与单号都拿不准——那是 D2 明确禁止的「猜」。</p>
 *
 * <p>不传（null）= 不记流水，保持旧行为。只有「退货冲原单」这两个入口需要传。</p>
 *
 * @param bizType  来源单据类型：SALES_RETURN / PURCHASE_RETURN
 * @param bizId    来源单据 id（退货单）
 * @param bizNo    来源单据号（退货单号）
 * @param bizDate  冲减发生日 = 退货单业务日期；null 时回退今天
 */
public record ArapAdjustSource(String bizType, Long bizId, String bizNo, LocalDate bizDate) {
}
