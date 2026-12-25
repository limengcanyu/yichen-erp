package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 银行对账单建单 / 改单入参（M81）。
 *
 * <p>改单只允许改 {@code beginBalance / endBalance / remark}：账户与期间建单后不可改，
 * 错就删单重建（§5.5）。行由单独的接口增删改，不在这里整单覆盖——
 * 整单覆盖会让已匹配的行静默消失。
 */
@Data
public class BankStatementSaveRequest {

    /** 银行存款科目编码（1002 前缀），建单后不可修改 */
    private String accountCode;
    /** yyyy-MM */
    private String period;
    private BigDecimal beginBalance;
    private BigDecimal endBalance;
    private String remark;

    /** 建单时可一次带上多行流水（前端表格录入） */
    private List<BankStatementLineRequest> lines;
}
