package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 生产成本口径订正的结果（M86，见 {@code docs/receipt-cost-split-design.md} D6）。
 *
 * <p>故意把「订正前的上下文」一起返回：订正额是靠余额倒推的（会计判断），
 * 人看到 {@code periodIssueAmount / periodReceiptAmount / splitAmountRatio} 才能判断
 * 「本期还有没有未完工的领料」——有就不要订正，否则那部分在制会被一起当成差异搬走。
 */
@Data
public class ProductionSplitFixView {

    private String period;
    /** 订正前 5001 的借方净额（负数 = 贷方余额；排除期末结转与历史订正） */
    private BigDecimal balance5001 = BigDecimal.ZERO;
    /** 本次订正金额（正数）= |balance5001|；撤销后返回的视图里为 0 */
    private BigDecimal fixAmount = BigDecimal.ZERO;
    /** 期间内领料金额（材料投入） */
    private BigDecimal periodIssueAmount = BigDecimal.ZERO;
    /** 期间内完工入库总额 */
    private BigDecimal periodReceiptAmount = BigDecimal.ZERO;
    /** 期间内「带材料分项」的完工金额 */
    private BigDecimal periodReceiptSplitAmount = BigDecimal.ZERO;
    /** 带分项完工金额 / 完工总额；1.00 = 本期完工全部拆行（无需订正），0.00 = 一笔都没带 */
    private BigDecimal splitAmountRatio = BigDecimal.ZERO;

    private Long voucherId;
    private String voucherNo;
    private LocalDate voucherDate;
    /** true = 本次是「重算」：期间里本来已有订正凭证，被逻辑删除后按新余额重建 */
    private boolean alreadyFixed;
}
