package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 发票明细行（M12-K-B）：进项发票一行对应一条采购入库单行，用于行级三单匹配。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_invoice_item")
public class FinInvoiceItem extends BaseEntity {
    private Long invoiceId;
    private Integer lineNo;
    /** 来源采购入库单行；手工行可为 null */
    private Long receiveItemId;
    /** 冗余的采购订单行，便于按订单行汇总 */
    private Long orderItemId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal amount;
    /** 红字行对应的原发票行 id（M46），正常票为空 */
    private Long originalItemId;
}
