package com.yichen.sales.mapper;

import com.yichen.common.spi.PeriodCloseCheckResult;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 关账检查用的只读查询（M58）：本期未审核的销售单据。
 * <p>不写 tenant_id：租户拦截器会给 {@code @Select} 自动补条件。
 * <p>报价单不计入：报价不占信用、不进 MRP、不碰库存（M48），未审报价不影响结账。
 */
@Mapper
public interface SalesCloseCheckMapper {

    /**
     * 业务日期落在 {@code [from, to)} 且状态为草稿/待审的销售单据。
     * <p>金额不给：出库表只有数量，报张数与单号即可。
     */
    @Select("SELECT doc_no AS \"docNo\", NULL::numeric AS amount, '销售订单 · ' || status AS note "
            + "  FROM sales_order WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND order_date >= #{from} AND order_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '销售出库 · ' || status FROM sales_delivery "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND delivery_date >= #{from} AND delivery_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '销售退货 · ' || status FROM sales_return "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND return_date >= #{from} AND return_date < #{to} "
            + "ORDER BY 1")
    List<PeriodCloseCheckResult.Item> selectUnreviewed(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
