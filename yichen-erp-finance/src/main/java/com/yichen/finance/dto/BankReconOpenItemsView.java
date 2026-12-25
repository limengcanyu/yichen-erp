package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 未达账项明细（M82）：某账户某个「已确认期间」快照下的企业侧 / 银行侧未达项 + 四类金额。
 *
 * <p>四类金额与 M81 余额调节表<b>必须一致</b>（同一份未达列表算出，T9 交叉护栏）：
 * 企业侧借 = 企业已收银行未收、企业侧贷 = 企业已付银行未付、
 * 银行侧收 = 银行已收企业未收、银行侧支 = 银行已付企业未付。</p>
 */
@Data
public class BankReconOpenItemsView {

    private String accountCode;
    private String accountName;
    /** 快照期间 yyyy-MM（已确认） */
    private String period;
    /** 账龄基准日 = 该期间末日 */
    private LocalDate asOf;
    /** 四类未达的 t0：该账户最早一张已确认对账单的期间首日 */
    private LocalDate periodFrom;

    private Totals totals;
    private List<BankOpenItemView> bookItems;
    private List<BankOpenItemView> bankItems;
    /** 两侧合计超过上限被截断 */
    private Boolean truncated;

    @Data
    public static class Totals {
        /** 企业已收、银行未收（企业侧借方） */
        private BigDecimal bookReceiptNotBank;
        /** 企业已付、银行未付（企业侧贷方） */
        private BigDecimal bookPaymentNotBank;
        /** 银行已收、企业未收（银行侧收入） */
        private BigDecimal bankReceiptNotBook;
        /** 银行已付、企业未付（银行侧支出） */
        private BigDecimal bankPaymentNotBook;
    }
}
