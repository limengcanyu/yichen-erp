package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 制造费用归集单（M59-B，V64）：一个期间一张，保存 = 全量替换明细。
 *
 * <p>状态：{@code DRAFT} 草稿 → {@code POSTED} 已过账（借 5101 / 贷 明细科目）→
 * {@code REVERSED} 已红冲。有分配批次时不允许红冲（明细还挂着分摊结果）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_overhead_period")
public class InvOverheadPeriod extends BaseEntity {
    /** yyyy-MM，与 fin_period.period 同类型同格式 */
    private String period;
    private BigDecimal totalAmount;
    private String voucherNo;
    private Long voucherId;
}
