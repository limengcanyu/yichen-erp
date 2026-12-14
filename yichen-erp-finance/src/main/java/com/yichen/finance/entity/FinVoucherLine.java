package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 凭证分录行：借贷二选一
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_voucher_line")
public class FinVoucherLine extends BaseEntity {
    private Long voucherId;
    private Integer lineNo;
    private String summary;
    private String subjectCode;
    private String subjectName;
    private BigDecimal debitAmount;
    private BigDecimal creditAmount;
}
