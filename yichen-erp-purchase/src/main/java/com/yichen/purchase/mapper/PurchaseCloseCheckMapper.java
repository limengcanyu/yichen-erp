package com.yichen.purchase.mapper;

import com.yichen.common.spi.PeriodCloseCheckResult;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 关账检查用的只读查询（M58）：本期未审核的采购单据。
 * <p>不写 tenant_id：租户拦截器会给 {@code @Select} 自动补条件（与项目其它自定义 SQL 一致）。
 */
@Mapper
public interface PurchaseCloseCheckMapper {

    /**
     * 业务日期落在 {@code [from, to)} 且状态为草稿/待审的采购单据。
     * <p>金额不给：各表金额列口径不一（入库只有数量），报张数即可，点开看单号。
     * <p>报价单不计入：它不产生库存与账务，未审报价不影响结账（设计 §4 表下注）。
     */
    @Select("SELECT doc_no AS \"docNo\", NULL::numeric AS amount, '采购请购 · ' || status AS note "
            + "  FROM pur_requisition WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND request_date >= #{from} AND request_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '采购订单 · ' || status FROM purchase_order "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND order_date >= #{from} AND order_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '采购入库 · ' || status FROM purchase_receive "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND receive_date >= #{from} AND receive_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '采购退货 · ' || status FROM purchase_return "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND return_date >= #{from} AND return_date < #{to} "
            + "ORDER BY 1")
    List<PeriodCloseCheckResult.Item> selectUnreviewed(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
