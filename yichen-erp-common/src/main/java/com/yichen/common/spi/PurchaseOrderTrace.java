package com.yichen.common.spi;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * 「入库单 ↔ 采购订单」关系查询（M12-K-A）。
 *
 * <p>方向说明：purchase 依赖 finance，finance 不能反向依赖 purchase。
 * 因此接口放 common，purchase 提供实现，finance（发票列表）按需可选注入。</p>
 */
public interface PurchaseOrderTrace {

    /** 入库单 id → 采购订单号；未关联订单的入库单不会出现在结果里 */
    Map<Long, String> orderNoByReceiveIds(Collection<Long> receiveIds);

    /** 按采购订单号（模糊）→ 该订单下所有入库单 id；查不到返回空集 */
    Set<Long> receiveIdsByOrderNo(String orderNo);
}
