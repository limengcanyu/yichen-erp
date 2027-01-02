package com.yichen.sales.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.sales.entity.SalesDeliveryItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;

@Mapper
public interface SalesDeliveryItemMapper extends BaseMapper<SalesDeliveryItem> {

    /**
     * 某订单行「已经退回过」的数量合计（M44）。
     *
     * <p>退回量落在出库行上（{@code returned_qty}），而超发校验的粒度是订单行，
     * 所以要跨该订单行的所有出库行求和。刻意不在订单行上加冗余字段：
     * {@code delivered_qty} 是承诺达成率的唯一真值，不能动（设计 §5④）。</p>
     */
    @Select("SELECT COALESCE(SUM(returned_qty), 0) FROM sales_delivery_item "
            + "WHERE order_item_id = #{orderItemId} AND deleted = FALSE")
    BigDecimal sumReturnedByOrderItem(@Param("orderItemId") Long orderItemId);

    /**
     * 价税分离不一致的出库行（M145 关账检查 {@code TAX_SPLIT_INCONSISTENT}，WARN）。
     *
     * <p>为什么要单独查行表：出库行是销项税额的<b>源头</b>，凭证「借 1122 含税 / 贷 6001 净额 /
     * 贷 2221-02 税额」就是按它拼的——应付/应收错了可能只是台账错，行错了等于凭证本身错。</p>
     *
     * <p>只查 net/tax <b>都非空</b>的行：V109 之前的历史行两列是 NULL，那属于「未拆分」而不是「拆错」。
     * 容差 0.01 按界面显示精度取（坑 42）。行表没有单号，join 头部取 {@code doc_no} 便于点名。</p>
     */
    @Select("""
            SELECT d.id, h.doc_no AS doc_no, d.amount, d.net_amount, d.tax_amount
            FROM sales_delivery_item d
            JOIN sales_delivery h ON h.id = d.delivery_id AND h.deleted = FALSE
            WHERE d.deleted = FALSE AND d.net_amount IS NOT NULL AND d.tax_amount IS NOT NULL
              AND ABS(d.net_amount + d.tax_amount - d.amount) > 0.01
            ORDER BY d.id
            """)
    java.util.List<java.util.Map<String, Object>> selectTaxSplitInconsistent();
}
