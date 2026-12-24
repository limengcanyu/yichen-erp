package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 归集单视图（M59-B）：一个期间的归集 + 分配状态 + 5101 余额对照。
 * <p>{@code glBalance} 是财务账上 5101 的本期借方余额，{@code glDiff = glBalance − 归集单合计}：
 * 用户绕过归集单手工记了 5101 时，这个差额要让他看见（设计 D16），不自动取小。
 */
@Data
public class OverheadPeriodView {
    private String period;
    private Long id;
    private String docNo;
    private String status;
    private String remark;
    private BigDecimal totalAmount;
    private String voucherNo;
    private Long voucherId;
    private List<OverheadItemView> items;

    /** 5101 制造费用本期借方余额 */
    private BigDecimal glBalance;
    /** = glBalance − totalAmount，正常 0 */
    private BigDecimal glDiff;
    /** 本期可参与分配的完工入库单数 / 已含 MES 附加费被排除的单数 */
    private Integer eligibleCount;
    private Integer excludedCount;
    private BigDecimal excludedAmount;

    private Long allocationId;
    private String allocationDocNo;
    private String allocationStatus;
    private BigDecimal allocationTotal;

    private boolean canSave;
    private boolean canPost;
    private boolean canReverse;
    private boolean canAllocate;
    private boolean periodClosed;
}
