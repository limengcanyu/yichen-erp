package com.yichen.inventory.mapper;

import com.yichen.common.spi.PeriodCloseCheckResult;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 关账检查用的只读查询（M58）：本期未审核的库存单据。
 * <p>不写 tenant_id：租户拦截器会给 {@code @Select} 自动补条件。
 */
@Mapper
public interface InventoryCloseCheckMapper {

    /**
     * 业务日期落在 {@code [from, to)} 且状态为草稿/待审的库存单据。
     * <p>{@code inv_status_transfer} 没有业务日期列（纯库存状态动作，发生时即业务时间），
     * 该表只能按 {@code created_time} 归期——设计 D6 的唯一例外，且它本来就不记账。
     */
    @Select("SELECT doc_no AS \"docNo\", NULL::numeric AS amount, '库存盘点 · ' || status AS note "
            + "  FROM inv_check WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND check_date >= #{from} AND check_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '库存调拨 · ' || status FROM inv_transfer "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND transfer_date >= #{from} AND transfer_date < #{to} "
            + "UNION ALL "
            + "SELECT doc_no, NULL::numeric, '状态转移 · ' || status FROM inv_status_transfer "
            + " WHERE deleted = FALSE AND status IN ('DRAFT','SUBMITTED') "
            + "   AND created_time >= #{from} AND created_time < #{to} "
            + "ORDER BY 1")
    List<PeriodCloseCheckResult.Item> selectUnreviewed(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
