package com.yichen.common.spi;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 「期初凭证里的存货科目净额」查询（M54）。
 *
 * <p>方向说明：{@code yichen-erp-inventory} 的期初库存单要与总账存货科目勾稽，
 * 但期初凭证在 finance，且业务模块之间不互相依赖（只依赖 common）。
 * 因此接口放 common，finance 提供实现，inventory 侧按需可选注入。</p>
 *
 * <p>注入口诀（AGENTS.md 坑 53）：消费方用 {@code ObjectProvider.orderedStream().findFirst()}
 * 取第一个实现，不要用 {@code getIfAvailable()}——多实现时它会抛 {@code NoUniqueBeanDefinitionException}。</p>
 */
public interface StockOpeningGlPort {

    /**
     * 截至 {@code asOf} 的期初凭证（{@code biz_type = 'OPENING'}）里存货科目的借方净额
     * （{@code 借 − 贷}，即资产方向为正）。没有期初凭证时返回 0。
     *
     * @param asOf 截止日（含），通常是期初日期
     */
    BigDecimal openingStockAmount(LocalDate asOf);
}
