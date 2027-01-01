package com.yichen.purchase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

@Mapper
public interface PurchaseReceiveItemMapper extends BaseMapper<PurchaseReceiveItem> {

    /**
     * 采购订单行 → 已开票数量汇总（M12-K-B）。
     * 一条订单行可能有多张入库单，已开票数量的真值只在入库行上。
     * 返回的行只填了 orderItemId 与 invoicedQty。
     */
    @Select("""
            <script>
            SELECT order_item_id AS orderItemId, SUM(COALESCE(invoiced_qty, 0)) AS invoicedQty
            FROM purchase_receive_item
            WHERE deleted = FALSE AND order_item_id IN
            <foreach collection="orderItemIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY order_item_id
            </script>
            """)
    List<PurchaseReceiveItem> sumInvoicedQtyByOrderItem(@Param("orderItemIds") Collection<Long> orderItemIds);

    /**
     * 条件累加已开票数量：结果必须落在 [0, quantity]，否则更新 0 行。
     * 用一条 UPDATE 兜住并发（两张发票同时开同一入库行时，后到的那张会失败）。
     */
    @Update("UPDATE purchase_receive_item SET invoiced_qty = COALESCE(invoiced_qty, 0) + #{delta}, "
            + "updated_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND deleted = FALSE "
            + "AND COALESCE(invoiced_qty, 0) + #{delta} >= 0 "
            + "AND COALESCE(invoiced_qty, 0) + #{delta} <= quantity")
    int addInvoicedQty(@Param("id") Long id, @Param("delta") BigDecimal delta);

    /**
     * 价税分离不一致的入库行（M144 关账检查 TAX_SPLIT_INCONSISTENT，WARN）。
     * <p>只查 net/tax <b>都非空</b>的行：V108 之前的历史行两列是 NULL，那属于「未拆分」而不是「拆错」
     * （读取侧按税 0 兜底，见 {@code TaxSplit.ofRow}）。容差 0.01 按界面显示精度取（坑 42）。
     */
    @Select("""
            SELECT id, doc_no, amount, net_amount, tax_amount
            FROM purchase_receive_item
            WHERE deleted = FALSE AND net_amount IS NOT NULL AND tax_amount IS NOT NULL
              AND ABS(net_amount + tax_amount - amount) > 0.01
            ORDER BY id
            """)
    List<java.util.Map<String, Object>> selectTaxSplitInconsistent();
}
