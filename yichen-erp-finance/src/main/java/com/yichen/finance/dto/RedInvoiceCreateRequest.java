package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 红字发票创建请求（M46）。
 *
 * <p>只收「引用哪张原票」与「冲多少」，其余全部从原票继承：发票类型、往来单、往来单位、
 * 来源单号、明细行的物料/单价/入库行 id。</p>
 */
@Data
public class RedInvoiceCreateRequest {

    /** 必填：被红冲的原发票 id（必须 ISSUED 且 direction = NORMAL） */
    private Long originalInvoiceId;

    /** 关联退货单类型：PUR_RET / SAL_RET，可空（可空时只冲原票额度） */
    private String sourceBizType;
    /** 关联退货单 id，与 sourceBizType 同时给或同时不给 */
    private Long sourceBizId;

    /** 可空；给了就与明细合计做 0.01 容差校验，不给则以明细合计为准 */
    private BigDecimal amount;

    /** 可空；不给则按原发票行整单全额复制（进项必须有行，才能回退已开票数量） */
    private List<RedInvoiceItemRequest> items;

    private String remark;
}
