-- V85：修「分批完工入库的分项被整额重复写」（M91）
--
-- 背景：OpenApiWriteService.stampCostBreakdown 按 biz_type + biz_id 一次刷该 MES 单据的
-- 全部 MES_IN 流水行。同一工单分两批完工时（两条 MES_IN、各自有 cost_amount），
-- 两行都拿到工单总额的分项，合计被放大一倍。
--
-- 真机唯一命中：WO202612240004 的同一 biz_id 两行，cost 各 100.00、material 各 200.00，
-- 合计 material 400 vs cost 200。正确形态是每行 100（= 100 × 200/200）。
-- 对照 WO-M59A-2：两行各 12.80 / 19.20，三项和分别等于本行 cost，本迁移不碰。
--
-- 只修这一种形态，判据四条同时成立（见 docs/receipt-breakdown-backfill-design.md D8）：
--   ① 同 biz_type + biz_id 下 MES_IN 行数 > 1
--   ② 三列分项在各行完全相同（整额重复写的指纹）
--   ③ Σ三项 > Σcost + 0.01（整额重复必然放大合计）
--   ④ Σcost <> 0（否则无法按比例分摊）
-- 「三项和 ≠ cost_amount」但只有一行、或各行分项不同的，一律不动——那是 M87 差异结转
-- 与费用分摊造成的合法状态（adjustByInbound 传 null 分项，只改金额不动构成）。
--
-- 修法：按 cost_amount 比例把 Σ分项 重新分摊到各行，最后一行吸收尾差（与 M59-A 同规则）。

WITH grp AS (
    SELECT biz_type,
           biz_id,
           COUNT(*)                                           AS row_cnt,
           COUNT(DISTINCT COALESCE(material_cost_amount, -1)) AS m_distinct,
           COUNT(DISTINCT COALESCE(labor_cost_amount, -1))    AS l_distinct,
           COUNT(DISTINCT COALESCE(overhead_cost_amount, -1)) AS o_distinct,
           SUM(COALESCE(cost_amount, 0))                      AS sum_cost,
           -- 单行值就是工单级总分项（整额重复写让每行都扛全额），
           -- 按 sum 取会把它再乘一次行数，分出来还是原值（真机首轮就是这么错的）
           MAX(material_cost_amount)                          AS target_m,
           MAX(labor_cost_amount)                             AS target_l,
           MAX(overhead_cost_amount)                          AS target_o
      FROM inv_transaction
     WHERE deleted = FALSE
       AND trans_type = 'MES_IN'
       AND material_cost_amount IS NOT NULL
     GROUP BY biz_type, biz_id
    HAVING COUNT(*) > 1
       AND COUNT(DISTINCT COALESCE(material_cost_amount, -1)) = 1
       AND COUNT(DISTINCT COALESCE(labor_cost_amount, -1)) = 1
       AND COUNT(DISTINCT COALESCE(overhead_cost_amount, -1)) = 1
       AND SUM(COALESCE(material_cost_amount, 0) + COALESCE(labor_cost_amount, 0)
               + COALESCE(overhead_cost_amount, 0)) > SUM(COALESCE(cost_amount, 0)) + 0.01
       AND SUM(COALESCE(cost_amount, 0)) <> 0
),
step1 AS (
    SELECT t.id,
           t.biz_type,
           t.biz_id,
           t.cost_amount,
           g.sum_cost, g.target_m, g.target_l, g.target_o,
           ROW_NUMBER() OVER (PARTITION BY t.biz_type, t.biz_id ORDER BY t.id) AS rn,
           COUNT(*)     OVER (PARTITION BY t.biz_type, t.biz_id)               AS cnt
      FROM inv_transaction t
      JOIN grp g ON g.biz_type = t.biz_type AND g.biz_id = t.biz_id
     WHERE t.deleted = FALSE
       AND t.trans_type = 'MES_IN'
),
step2 AS (
    SELECT s.*,
           ROUND(s.target_m * s.cost_amount / s.sum_cost, 4) AS m_calc,
           ROUND(s.target_l * s.cost_amount / s.sum_cost, 4) AS l_calc,
           ROUND(s.target_o * s.cost_amount / s.sum_cost, 4) AS o_calc
      FROM step1 s
),
step3 AS (
    SELECT s.*,
           COALESCE(SUM(s.m_calc) OVER (PARTITION BY s.biz_type, s.biz_id
                                        ORDER BY s.rn ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS m_prev,
           COALESCE(SUM(s.l_calc) OVER (PARTITION BY s.biz_type, s.biz_id
                                        ORDER BY s.rn ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS l_prev,
           COALESCE(SUM(s.o_calc) OVER (PARTITION BY s.biz_type, s.biz_id
                                        ORDER BY s.rn ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS o_prev
      FROM step2 s
)
UPDATE inv_transaction t
   SET material_cost_amount = CASE WHEN t.material_cost_amount IS NULL THEN NULL
                                   WHEN s.rn = s.cnt THEN s.target_m - s.m_prev ELSE s.m_calc END,
       labor_cost_amount    = CASE WHEN t.labor_cost_amount IS NULL THEN NULL
                                   WHEN s.rn = s.cnt THEN s.target_l - s.l_prev ELSE s.l_calc END,
       overhead_cost_amount = CASE WHEN t.overhead_cost_amount IS NULL THEN NULL
                                   WHEN s.rn = s.cnt THEN s.target_o - s.o_prev ELSE s.o_calc END
  FROM step3 s
 WHERE t.id = s.id;

-- 守卫：修正后不允许再存在「多行 + 分项完全相同 + Σ三项 > Σcost」的组。
-- 留着它再跑一次仍然命中，说明上面的分摊没落地（比如 cost_amount 合计为 0 被 HAVING 排掉）。
DO $$
DECLARE
    leftover INTEGER;
BEGIN
    SELECT COUNT(*) INTO leftover
      FROM (
            SELECT biz_type, biz_id
              FROM inv_transaction
             WHERE deleted = FALSE
               AND trans_type = 'MES_IN'
               AND material_cost_amount IS NOT NULL
             GROUP BY biz_type, biz_id
            HAVING COUNT(*) > 1
               AND COUNT(DISTINCT COALESCE(material_cost_amount, -1)) = 1
               AND COUNT(DISTINCT COALESCE(labor_cost_amount, -1)) = 1
               AND COUNT(DISTINCT COALESCE(overhead_cost_amount, -1)) = 1
               AND SUM(COALESCE(material_cost_amount, 0) + COALESCE(labor_cost_amount, 0)
                       + COALESCE(overhead_cost_amount, 0)) > SUM(COALESCE(cost_amount, 0)) + 0.01
           ) alive;
    IF leftover > 0 THEN
        RAISE EXCEPTION 'V85 校验失败：仍有 % 组整额重复写的完工入库分项', leftover;
    END IF;
END $$;
