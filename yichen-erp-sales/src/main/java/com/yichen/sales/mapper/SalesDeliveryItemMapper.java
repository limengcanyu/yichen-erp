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
}
