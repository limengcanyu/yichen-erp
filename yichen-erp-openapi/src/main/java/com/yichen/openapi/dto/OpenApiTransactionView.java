package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 按业务单号反查库存流水（M106 对账专用）。
 *
 * <p>为什么单独一个 DTO 而不是复用 {@code InvTransaction} 实体：开放接口不能把内部表的
 * {@code biz_id}（幂等记录 id）、审计字段与 {@code balance_qty} 暴露出去，
 * 而且实体里的 {@code materialId} 是 Long，序列化成 JSON 数字会在前端丢精度（M96~M98 的 id 收口口径）。
 */
@Data
public class OpenApiTransactionView {

    /** 业务单号（MES 侧传的 externalNo：领料单号 / 退料单号 / 工单号） */
    private String bizNo;

    /** 流水类型：MES_IN 入库 / MES_OUT 出库 */
    private String transType;

    /** 物料 id（字符串，避免前端精度丢失） */
    private String materialId;

    /** 数量：入库为正、出库为负，与 {@code inv_transaction.quantity} 同号 */
    private BigDecimal quantity;

    /** 成本金额（入库为正、出库为正，符号跟随后端记录） */
    private BigDecimal costAmount;

    /** 来源单据类型：MES_WORK_ORDER（完工/退料入库）或 MES_ISSUE（领料出库） */
    private String bizType;

    /** 关联凭证号；没有凭证时为 null */
    private String voucherNo;
}
