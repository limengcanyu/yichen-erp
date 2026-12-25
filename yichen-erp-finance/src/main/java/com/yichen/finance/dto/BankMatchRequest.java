package com.yichen.finance.dto;

import lombok.Data;

/** 手工匹配入参（M81）：指定要把这条流水配到哪一条凭证现金分录 */
@Data
public class BankMatchRequest {
    private Long voucherLineId;
}
