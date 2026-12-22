package com.yichen.common.spi;

/**
 * 往来单位的最小展示信息（编码 + 名称 + 账期），用于报表回填与期初往来推算到期日（M55）。
 *
 * @param id         往来单位 id
 * @param code       编码（如 CUST-001）
 * @param name       名称
 * @param creditDays 账期天数（客户/供应商主数据维护；可空 = 未设置，调用方按 30 天缺省）
 */
public record PartnerRef(Long id, String code, String name, Integer creditDays) {
}
