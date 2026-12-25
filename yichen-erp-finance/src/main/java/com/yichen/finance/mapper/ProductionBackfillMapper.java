package com.yichen.finance.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 生产流水补账取数（M41，见 {@code docs/production-cost-voucher-design.md} §5.6）。
 *
 * <p>finance 不依赖 inventory（依赖方向：业务模块之间不互相依赖），所以这里直接用 SQL 读
 * {@code inv_transaction}，与 M40 的 {@code InventoryCostMapper} 同款做法：
 * <ul>
 *   <li>{@code deleted = FALSE} 必须手写——自定义 {@code @Select} 不会自动加逻辑删除条件；</li>
 *   <li>租户条件由 {@code TenantLineInnerInterceptor} 拼，**不要手写 tenant_id**；</li>
 *   <li>金额方向靠 {@code quantity} 符号，不按 {@code trans_type} 判断（M40 口径 C1）。</li>
 * </ul>
 */
@Mapper
public interface ProductionBackfillMapper {

    /**
     * 按「流水类型 + MES 记录 id」聚合，得到每条该补一张凭证的单元。
     *
     * <p>{@code biz_id IS NOT NULL} 是硬条件：没有 MES 记录 id 就没有幂等键，
     * 补账会变成「每跑一次多一张凭证」。{@code MIN(...)} 取最早流水时间作为凭证日期。
     */
    @Select("""
            SELECT t.trans_type                             AS trans_type,
                   t.biz_id                                 AS biz_id,
                   MIN(COALESCE(t.trans_time, t.created_time))::date AS voucher_date,
                   SUM(CASE WHEN t.quantity > 0 THEN t.cost_amount ELSE -t.cost_amount END) AS amount,
                   SUM(CASE WHEN t.quantity > 0 THEN t.material_cost_amount
                            ELSE -t.material_cost_amount END) AS material_cost
            FROM inv_transaction t
            WHERE t.deleted = FALSE
              AND t.biz_id IS NOT NULL
              AND t.trans_type IN ('MES_IN', 'MES_OUT')
            GROUP BY t.trans_type, t.biz_id
            ORDER BY MIN(COALESCE(t.trans_time, t.created_time)), t.trans_type
            """)
    List<ProductionFlowRow> selectUnbookedFlows();

    /**
     * @param transType   流水类型：MES_IN 完工入库 / MES_OUT 领料出库
     * @param bizId       MES 业务记录 id（补账的幂等键）
     * @param voucherDate 最早流水日期（凭证日期，落在哪个期间就记哪个期间）
     * @param amount      带符号净额：入库为正、出库为负
     * @param materialCost 材料分项净额（M86）：没有分项的历史流水为 null，poster 会按「整额当材料」处理
     */
    @Data
    class ProductionFlowRow {
        private String transType;
        private Long bizId;
        private LocalDate voucherDate;
        private BigDecimal amount;
        private BigDecimal materialCost;
    }
}
