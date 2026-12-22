package com.yichen.common.spi;

import java.math.BigDecimal;

/**
 * 退货单金额只读查询（M46 红字发票的「红冲金额不得超过退货单金额」校验）。
 *
 * <p>与 {@link PurchaseOrderTrace} 同理：purchase / sales 依赖 finance，finance 不能反向依赖它们，
 * 所以接口放 common，由业务模块提供实现，finance 侧通过 {@code ObjectProvider} 可选注入。
 * 拿不到实现时（单模块部署）调用方应跳过该校验而不是报错。</p>
 */
public interface ReturnAmountTrace {

    /**
     * 退货单金额（无税口径，与发票金额同口径）。
     *
     * @param bizType 退货单类型：PUR_RET / SAL_RET
     * @param bizId   退货单 id
     * @return 退货单金额；单据不存在时返回 null
     */
    BigDecimal returnAmount(String bizType, Long bizId);
}
