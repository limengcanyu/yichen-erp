package com.yichen.inventory.dto;

import lombok.Data;

/**
 * 差异结转/反做请求（M87 / M127）。
 *
 * <p>M127 起多两个字段：账面余额含非差异时默认拒绝结转，{@code force=true} 才放行并留痕。
 * 试算与反做忽略 {@code force}。
 */
@Data
public class CostVarianceCloseRequest {
    /** 期间，形如 2026-12；余额由服务端按截至期末的累计口径现算 */
    private String period;

    /** M127：已知余额含非差异仍要结转 */
    private Boolean force;

    /** M127：强制结转的原因；{@code force=true} 且为空时，服务端兜一条「未填写原因」 */
    private String forceReason;
}
