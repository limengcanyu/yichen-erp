package com.yichen.common.spi;

/**
 * 往来单位的最小展示信息（编码 + 名称），用于报表回填。
 *
 * @param id   往来单位 id
 * @param code 编码（如 CUST-001）
 * @param name 名称
 */
public record PartnerRef(Long id, String code, String name) {
}
