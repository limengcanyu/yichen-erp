package com.yichen.finance.dto;

import com.yichen.finance.entity.FinBankStatement;
import com.yichen.finance.entity.FinBankStatementLine;
import lombok.Data;

import java.util.List;

/** 对账单详情（M81）：头 + 流水行，一次取回，避免前端两次请求拼装 */
@Data
public class BankStatementDetailView {
    private FinBankStatement statement;
    private List<FinBankStatementLine> lines;
}
