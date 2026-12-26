package com.yichen.inventory.dto;

import lombok.Data;

/** 差异结转/反做请求（M87）：只带期间，余额由服务端按累计口径现算 */
@Data
public class CostVarianceCloseRequest {
    private String period;
}
