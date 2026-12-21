package com.yichen.finance.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 盘点差异 / 手工库存修正的补账取数（M42，见 {@code docs/stock-adjust-voucher-design.md} §5.7）。
 *
 * <p>finance 不依赖 inventory，所以这里直接用 SQL 读 {@code inv_transaction}（与 M40 的
 * {@code InventoryCostMapper}、M41 的 {@code ProductionBackfillMapper} 同款做法）：
 * <ul>
 *   <li>{@code deleted = FALSE} 必须手写——自定义 {@code @Select} 不会自动加逻辑删除条件；</li>
 *   <li>租户条件由 {@code TenantLineInnerInterceptor} 拼，<b>不要手写 tenant_id</b>；</li>
 *   <li>金额方向靠 {@code quantity} 符号，不按 {@code trans_type} 判断（M40 口径 C1）。</li>
 * </ul>
 */
@Mapper
public interface StockAdjustBackfillMapper {

    /**
     * 两段 UNION ALL 拼出「每张该补一张凭证」的单元：
     * <ul>
     *   <li><b>盘点</b>：按 {@code biz_id}（盘点单 id）聚合，同一张单的盘盈盘亏合成一条净额；</li>
     *   <li><b>手工修正</b>：{@code MANUAL_ADJUST} 没有业务单据（{@code biz_id} 为 null），
     *       按流水 {@code id} 聚合——一笔修正恰好一条流水，天然满足「一笔一张凭证」。</li>
     * </ul>
     * {@code MIN(COALESCE(trans_time, created_time))::date} 取最早流水日期作为凭证日期，
     * 补出来的凭证落在业务发生日而不是补账日。
     *
     * <p><b>不带 {@code HAVING SUM(...) <> 0}</b>：净额为 0 的单元（盘点盈亏相抵、物料无成本价）
     * 必须出现在结果里交给 Java 侧计 {@code skippedZeroAmount}。加了 HAVING 它们会被静默滤掉，
     * 计数分支变成死代码——「0 金额被静默忽略」正是 M41 坑 45 要避免的。
     */
    @Select("""
            SELECT 'INV_CHECK' AS biz_type,
                   t.biz_id    AS biz_id,
                   MIN(COALESCE(t.trans_time, t.created_time))::date AS voucher_date,
                   SUM(CASE WHEN t.quantity > 0 THEN COALESCE(t.cost_amount, 0)
                            ELSE -COALESCE(t.cost_amount, 0) END) AS amount
            FROM inv_transaction t
            WHERE t.deleted = FALSE
              AND t.biz_id IS NOT NULL
              AND t.trans_type IN ('CHECK_IN', 'CHECK_OUT')
            GROUP BY t.biz_id
            UNION ALL
            SELECT 'MANUAL_ADJUST' AS biz_type,
                   t.id            AS biz_id,
                   MIN(COALESCE(t.trans_time, t.created_time))::date AS voucher_date,
                   SUM(CASE WHEN t.quantity > 0 THEN COALESCE(t.cost_amount, 0)
                            ELSE -COALESCE(t.cost_amount, 0) END) AS amount
            FROM inv_transaction t
            WHERE t.deleted = FALSE
              AND t.biz_type = 'MANUAL_ADJUST'
              AND t.biz_id IS NULL
              AND t.trans_type IN ('OTHER_IN', 'OTHER_OUT')
            GROUP BY t.id
            ORDER BY voucher_date, biz_type, biz_id
            """)
    List<StockAdjustFlowRow> selectUnbookedFlows();

    /**
     * @param bizType     凭证业务类型：INV_CHECK 盘点 / MANUAL_ADJUST 手工修正
     * @param bizId       幂等键：盘点单 id / 流水 id
     * @param voucherDate 最早流水日期（凭证日期）
     * @param amount      带符号净额：盘盈为正、盘亏为负
     */
    @Data
    class StockAdjustFlowRow {
        private String bizType;
        private Long bizId;
        private LocalDate voucherDate;
        private BigDecimal amount;
    }
}
