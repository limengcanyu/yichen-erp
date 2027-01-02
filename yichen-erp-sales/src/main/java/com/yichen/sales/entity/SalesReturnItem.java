package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 销售退货单行（M44）：来源出库行必填，售价与批次从这里继承
 *
 * <p>售价（{@code price}/{@code amount}）与成本（{@code unitCost}/{@code costAmount}）是两个字段，
 * 绝不能合并——前者冲应收与收入，后者回冲存货与主营业务成本（设计 §5⑥）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_return_item")
public class SalesReturnItem extends BaseEntity {

    private Long returnId;
    /** 来源出库行（必填） */
    private Long deliveryItemId;
    /** 来源出库单（冗余：应收冲减按出库单粒度） */
    private Long deliveryId;
    /** 来源订单行，可空（无订单的直接出库） */
    private Long orderItemId;
    private Long materialId;
    /** 出库行批次；跨批拼接串时审核按原出库流水摊分 */
    private String batchNo;
    /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用；数量必须等于个数 */
    private String serialNos;
    private BigDecimal quantity;
    /** 原出库售价，服务端强制取 */
    private BigDecimal price;
    private BigDecimal amount;

    /** 税率（M145）：继承<b>来源出库行</b>的快照，不重新取物料当前值 */
    private BigDecimal taxRate;

    /** 冲回的不含税收入（M145）：按本行金额重新价内拆分 */
    private BigDecimal netAmount;

    /** 冲回的销项税额（M145） */
    private BigDecimal taxAmount;

    /**
     * 价税模式快照（M146）：{@code INCLUSIVE} 价内（单价含税）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>从上游行继承而非按当前单据头重取——上游改了口径也不该让已下的行金额漂移。</p>
     */
    private String taxMode;
    /** 成本单价（审核时按原出库成本摊出，仅供展示） */
    private BigDecimal unitCost;
    /** 本次退货成本金额（回冲 6401） */
    private BigDecimal costAmount;
    private String rowStatus;

    /** 明细展示回填（不落库） */
    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
    @TableField(exist = false)
    private String deliveryDocNo;
    /** 来源出库行当时的出库数量与已退量（退货前快照，便于对账） */
    @TableField(exist = false)
    private BigDecimal outboundQty;
    @TableField(exist = false)
    private BigDecimal returnedQty;
}
