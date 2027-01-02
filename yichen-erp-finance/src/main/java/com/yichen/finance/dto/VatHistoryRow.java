package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 增值税申报底稿的「未拆税历史行」（M147）。
 *
 * <p>M144 / M145 之前的入库、出库、退货行没有 {@code tax_rate} / {@code tax_amount}，金额整体含税、
 * 拆不出税额。它们不能进任何税率档（会把税额算成 0 拉低申报数），也不能静默丢弃（用户会以为漏了数据），
 * 所以单列一张清单：只报单据类型、行数、金额（D6）。
 */
@Data
public class VatHistoryRow {

    /** OUTPUT 销项 / INPUT 进项 */
    private String direction;
    /** SD 销售出库 / SR 销售退货 / PR 采购入库 / PT 采购退货 */
    private String docType;
    /** 行数 */
    private Integer lineCount;
    /** 含税金额（退货取负） */
    private BigDecimal amount;
}
