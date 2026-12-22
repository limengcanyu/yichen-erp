package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 「其他经营性项目」行的科目级明细。
 * <p>
 * 只列出「不在间接法清单内、本期变动非零」的非现金、非损益、非权益科目（见 design §4 D3）。
 * 该行为空说明口径健康；非空时必须能从编码看出是哪个科目没进清单。
 */
@Data
public class SubjectChange {
    private String subjectCode;
    private String subjectName;
    /** 贷 − 借（正数=该项目增加了净利润→现金的调节，方向上等于现金流入） */
    private BigDecimal amount;
}
