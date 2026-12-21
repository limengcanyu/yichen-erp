package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 会计科目（MVP 预置 11 个，见 V45/V47 迁移）
 *
 * <p>现金流三列（V47）：{@code isCash} 标记现金及现金等价物，现金流量表据此识别现金流；
 * {@code cashFlowCategory} / {@code cashFlowItem} 只挂在非现金科目上（现金科目的方向由
 * 凭证现金净额决定，不需要项目）。见 docs/cash-flow-design.md
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_account")
public class FinAccount extends BaseEntity {
    private String code;
    private String name;
    private String category;

    /** 是否现金及现金等价物（1001 库存现金 / 1002 银行存款） */
    private Boolean isCash;
    /** 现金流活动类别 OPERATING / INVESTING / FINANCING，NULL = 不参与 */
    private String cashFlowCategory;
    /** 现金流量表项目名，如「销售商品、提供劳务收到的现金」 */
    private String cashFlowItem;
}
