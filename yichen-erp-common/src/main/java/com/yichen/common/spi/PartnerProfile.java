package com.yichen.common.spi;

/**
 * 往来单位的抬头信息（M83）：对账单要打印「客户名称 / 联系人 / 电话 / 地址 / 账期」。
 *
 * <p><b>为什么不给 {@link PartnerRef} 加字段</b>：它是 record，加字段等于改构造签名，
 * 会牵连账龄表（M50）、期初往来（M55）、信用敞口（M47）三处既有调用；而这三处一个字段都不需要。
 * 所以另立一个更强的查询，走 {@link PartnerDirectory#profile} 这个<b>带默认实现</b>的新方法——
 * 默认返回 null 表示「本实现不支持抬头」，调用方降级为只显示编码与名称（{@code docs/arap-statement-design.md} D9）。</p>
 *
 * @param id         往来单位 id
 * @param code       编码
 * @param name       名称
 * @param contact    联系人（可空）
 * @param phone      电话（可空）
 * @param email      邮箱（可空）
 * @param address    地址（可空）
 * @param creditDays 账期天数（可空 = 未设置，调用方按 30 天缺省）
 */
public record PartnerProfile(Long id, String code, String name, String contact, String phone,
                             String email, String address, Integer creditDays) {
}
