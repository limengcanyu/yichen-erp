package com.yichen.purchase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.purchase.entity.PurchasePriceAgreement;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * 供应商价格协议（M136）。
 *
 * <p>自定义 SQL 不写 tenant_id：租户拦截器会给 {@code @Select} 自动补条件（与
 * {@code SalesPriceAgreementMapper} 同口径，坑 240）。单表查询，不涉及 join —— join 场景下拦截器
 * 补条件的行为不可靠，需要多表就分两次查。</p>
 */
@Mapper
public interface PurchasePriceAgreementMapper extends BaseMapper<PurchasePriceAgreement> {

    /**
     * 取价命中：同供应商同物料、启用中、单据日期落在生效区间内。
     *
     * <p>排序第二键 {@code valid_from DESC NULLS LAST}：同一供应商同物料在时间上分段（如「2026 老价 / 2027 新价」）时
     * 取「生效起点更晚」的当期价；{@code NULL} 视为 -∞，必须排在「有起点」的之后
     * （PostgreSQL 的 DESC 默认 NULLS FIRST，要显式 LAST）。</p>
     */
    @Select("SELECT * FROM pur_price_agreement "
            + " WHERE deleted = FALSE AND status = 'ENABLED' "
            + "   AND supplier_id = #{supplierId} AND material_id = #{materialId} "
            + "   AND (valid_from IS NULL OR valid_from <= #{date}) "
            + "   AND (valid_to   IS NULL OR valid_to   >= #{date}) "
            + " ORDER BY valid_from DESC NULLS LAST "
            + " LIMIT 1")
    PurchasePriceAgreement selectMatch(@Param("supplierId") Long supplierId,
                                       @Param("materialId") Long materialId,
                                       @Param("date") LocalDate date);

    /**
     * 同供应商同物料的全部协议行（含 DISABLED），用于保存前的冲突校验。
     *
     * <p>必须含停用行：它们的键仍然占着唯一索引，若校验跳过停用行，
     * 用户建一条与停用行冲突的价会撞库层唯一索引并收到一句数据库原文（设计 D5 的反面）。</p>
     */
    @Select("SELECT * FROM pur_price_agreement "
            + " WHERE deleted = FALSE AND supplier_id = #{supplierId} AND material_id = #{materialId} "
            + "   AND (CAST(#{excludeId} AS BIGINT) IS NULL OR id <> #{excludeId})")
    List<PurchasePriceAgreement> selectBySupplierMaterial(@Param("supplierId") Long supplierId,
                                                          @Param("materialId") Long materialId,
                                                          @Param("excludeId") Long excludeId);
}
