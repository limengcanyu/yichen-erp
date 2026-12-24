package com.yichen.purchase.support;

import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseSupplierMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 付款账期天数的<b>唯一实现</b>（M62）。
 *
 * <p>采购入库（M38）与委外加工费（M62）都要算「到期日 = 业务日 + 账期」，两个模块各写一份
 * 就会出现两套口径——比如一边改了缺省天数、另一边没改，逾期分析立刻对不上。
 * 这里只负责「供应商 → 天数」这一段；「订单级 paymentDays 覆盖供应商账期」属于采购订单的语义，
 * 留在 {@code PurchaseReceiveService} 里判断（委外单没有订单级账期，见设计 §7-3）。
 *
 * <p>三层回退，任何一层缺失都<b>不能 500</b>（供应商被软删后历史单据仍要能算到期日）：
 * 供应商 {@code creditDays} → 缺省 30 天。
 */
@Component
@RequiredArgsConstructor
public class PaymentTerms {

    /** 缺省账期：与 M38 保持一致（月结 30 天） */
    public static final int DEFAULT_CREDIT_DAYS = 30;

    private final BaseSupplierMapper supplierMapper;

    /**
     * 供应商账期天数。
     *
     * @param supplierId 供应商 id，可为 null（未指定供应商的单据）
     * @return 非负天数；供应商不存在、{@code creditDays} 为空或负数时一律回 {@value #DEFAULT_CREDIT_DAYS}
     */
    public int creditDays(Long supplierId) {
        if (supplierId == null) {
            return DEFAULT_CREDIT_DAYS;
        }
        BaseSupplier supplier = supplierMapper.selectById(supplierId);
        if (supplier == null || supplier.getCreditDays() == null || supplier.getCreditDays() < 0) {
            return DEFAULT_CREDIT_DAYS;
        }
        return supplier.getCreditDays();
    }
}
