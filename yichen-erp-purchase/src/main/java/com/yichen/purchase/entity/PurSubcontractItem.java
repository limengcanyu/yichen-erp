package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外加工成品行（M60）：加工出来的东西 + 加工费单价。
 *
 * <p>issuedComponentAmount 是本行累计发料成本（1408 借方），
 * 收货时按「本次收货量 ÷ 订单数量」比例转出，最后一次收货吸收尾差。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_item")
public class PurSubcontractItem extends BaseEntity {

    private Long subcontractId;
    private Integer lineNo;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal unitPrice;
    private BigDecimal receivedQty;
    private BigDecimal issuedComponentAmount;
    private BigDecimal receivedComponentAmount;

    /** M121：本行累计已退料金额；分摊基数 = issuedComponentAmount + 本列，转出上限仍按 issued − received */
    private BigDecimal returnedComponentAmount;

    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
    @TableField(exist = false)
    private List<PurSubcontractComponent> components = new ArrayList<>();
}
