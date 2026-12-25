package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 费用报销明细（M77）：一行一个 6 开头费用科目，同一科目允许多行（不同事由分开写）。
 *
 * <p>冗余 {@code doc_no}（BaseEntity 自带）便于按单号查明细与排错；
 * 不用它做业务判断——归属关系只认 {@code claimId}。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_expense_claim_item")
public class FinExpenseClaimItem extends BaseEntity {

    private Long claimId;
    private Integer lineNo;
    /** 必须是 6 开头的启用 EXPENSE 科目：5001/5002 也是 EXPENSE，要靠编码前缀排除（D2 / 坑 66） */
    private String subjectCode;
    /** 冗余科目名：科目改名后历史单据仍显示当时的名字 */
    private String subjectName;
    /** 必须 > 0（坑 35） */
    private BigDecimal amount;
    /** 摘要，直接作为凭证行摘要 */
    private String summary;
}
