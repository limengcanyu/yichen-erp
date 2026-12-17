package com.yichen.common.spi;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 采购入库行的读取与「已开票数量」累加（M12-K-B 发票行级校验）。
 *
 * <p>与 {@link PurchaseOrderTrace} 同理：purchase 依赖 finance，finance 不能反向依赖 purchase，
 * 所以接口放 common、purchase 提供实现，finance 侧可选注入。</p>
 */
public interface PurchaseReceiveTrace {

    /** 入库单 id → 行（含已开票数量）；入库单不存在或已删除时返回空列表 */
    List<ReceiveLine> receiveLines(Long receiveId);

    /** 采购订单行 id → 已开票数量（同订单行多条入库行求和，只返回有值的行） */
    Map<Long, BigDecimal> orderItemInvoicedQty(Collection<Long> orderItemIds);

    /**
     * 累加（传负数即回退）入库行的已开票数量。
     * 条件更新：累加后必须落在 [0, quantity] 区间内，否则该行更新 0 行，调用方据此判超开并回滚整单。
     *
     * @return 实际更新的行数；小于 map 大小说明有行超开/回退越界
     */
    int incrementInvoicedQty(Map<Long, BigDecimal> deltaByReceiveItemId);
}
