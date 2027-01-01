package com.yichen.sales.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.sales.entity.SalesPriceAgreement;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 客户价格协议（M135）。
 *
 * <p>自定义 SQL 不写 tenant_id：租户拦截器会给 {@code @Select} 自动补条件（与
 * {@code SalesCloseCheckMapper} 同口径）。</p>
 */
@Mapper
public interface SalesPriceAgreementMapper extends BaseMapper<SalesPriceAgreement> {

    /**
     * 取价命中：同客户同物料、启用中、数量落档、单据日期落在生效区间内，取「档位最高」的一条。
     *
     * <p>排序第二键 {@code valid_from DESC NULLS LAST}：同一档位在时间上分段时取「生效起点更晚」的当期价；
     * {@code NULL} 视为 -∞，必须排在「有起点」的之后（PostgreSQL 的 DESC 默认 NULLS FIRST，要显式 LAST）。</p>
     */
    @Select("SELECT * FROM sal_price_agreement "
            + " WHERE deleted = FALSE AND status = 'ENABLED' "
            + "   AND customer_id = #{customerId} AND material_id = #{materialId} "
            + "   AND min_qty <= #{quantity} "
            + "   AND (valid_from IS NULL OR valid_from <= #{date}) "
            + "   AND (valid_to   IS NULL OR valid_to   >= #{date}) "
            + " ORDER BY min_qty DESC, valid_from DESC NULLS LAST "
            + " LIMIT 1")
    SalesPriceAgreement selectMatch(@Param("customerId") Long customerId,
                                    @Param("materialId") Long materialId,
                                    @Param("quantity") BigDecimal quantity,
                                    @Param("date") LocalDate date);

    /**
     * 同客户同物料的全部协议行（含 DISABLED），用于保存前的冲突校验。
     *
     * <p>必须含停用行：它们的键仍然占着唯一索引，若校验跳过停用行，
     * 用户建一条与停用行冲突的价会撞库层唯一索引并收到一句数据库原文（设计 D5 的反面）。</p>
     */
    @Select("SELECT * FROM sal_price_agreement "
            + " WHERE deleted = FALSE AND customer_id = #{customerId} AND material_id = #{materialId} "
            + "   AND (CAST(#{excludeId} AS BIGINT) IS NULL OR id <> #{excludeId})")
    List<SalesPriceAgreement> selectByCustomerMaterial(@Param("customerId") Long customerId,
                                                       @Param("materialId") Long materialId,
                                                       @Param("excludeId") Long excludeId);
}
