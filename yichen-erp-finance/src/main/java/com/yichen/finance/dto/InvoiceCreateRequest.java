package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

@Data
public class InvoiceCreateRequest {
    /** OUTPUT 销项 / INPUT 进项 */
    private String invoiceType;
    private Long targetId;
    /** 不带明细行时必填；带 items 时可省略，由服务端按行汇总 */
    private BigDecimal amount;
    private String remark;
    /** 进项可按入库行开票（M12-K-B）；为空走总额开票的老流程 */
    private List<InvoiceItemRequest> items;
}
