-- M113 补丁：把「物料级有值、仓级无值 / 仓级不等」的历史行收敛为「未指定仓」
--
-- 背景（真机 2026-12-27 实测）：inv_stock_daily 的 1 月 14 行、9 月 55 行来自历史 capture（当时还没有仓级），
-- 12 月有 29 行「物料级 = 当时的台账快照，仓级 = 事后的流水回放」，两者不同源，仓级甚至出现 -9 的负库存。
-- 那条混源路径已在 StockDailyService.backfill 里用「物料级没写进去 → 仓级也不写」闸门堵住（同源同判定），
-- 本脚本只负责把已有存量修成不变量：任一 (tenant, material, stat_date) 上 Σ_wh == daily。
--
-- 口径：不编造仓库分布。仓级明细与物料级不一致时，删掉仓级明细、改记 1 条 warehouse_id = 0（未指定仓），
-- 值直接取物料级 —— 「不知道是哪个仓」比「假装知道」诚实，也与台账里 warehouse_id 为空的语义一致。
-- 幂等：第二次执行时 Σ_wh 已等于 daily，两条语句都不会命中任何行。

-- 1) 删掉与物料级不一致的仓级明细（含「仓级多出物料级没有的日期」不在此列，见注释末）
DELETE FROM inv_stock_daily_wh w
WHERE EXISTS (
    SELECT 1
    FROM inv_stock_daily d
    LEFT JOIN (
        SELECT tenant_id, material_id, stat_date,
               SUM(quantity) q, SUM(qc_qty) qc, SUM(blocked_qty) bl, SUM(stock_value) sv
        FROM inv_stock_daily_wh
        GROUP BY tenant_id, material_id, stat_date
    ) s ON s.tenant_id = d.tenant_id AND s.material_id = d.material_id AND s.stat_date = d.stat_date
    WHERE d.tenant_id = w.tenant_id
      AND d.material_id = w.material_id
      AND d.stat_date = w.stat_date
      AND (COALESCE(s.q, 0) <> d.quantity
        OR COALESCE(s.qc, 0) <> d.qc_qty
        OR COALESCE(s.bl, 0) <> d.blocked_qty
        OR COALESCE(s.sv, 0) <> d.stock_value)
);

-- 2) 给「物料级有行、仓级此刻无行」的 (tenant, material, date) 补 1 条未指定仓行，值取物料级
INSERT INTO inv_stock_daily_wh (id, tenant_id, warehouse_id, material_id, stat_date,
                                quantity, qc_qty, blocked_qty, stock_value, created_time, updated_time)
SELECT (SELECT COALESCE(MAX(id), 0) FROM inv_stock_daily_wh)
           + ROW_NUMBER() OVER (ORDER BY d.tenant_id, d.material_id, d.stat_date),
       d.tenant_id, 0, d.material_id, d.stat_date,
       d.quantity, d.qc_qty, d.blocked_qty, d.stock_value, NOW(), NOW()
FROM inv_stock_daily d
LEFT JOIN (
    SELECT tenant_id, material_id, stat_date
    FROM inv_stock_daily_wh
    GROUP BY tenant_id, material_id, stat_date
) s ON s.tenant_id = d.tenant_id AND s.material_id = d.material_id AND s.stat_date = d.stat_date
WHERE s.material_id IS NULL;

-- 备注：仓级有行但物料级无行的孤儿（历史 capture 从未覆盖到的日期）不在本脚本处理范围——
-- 物料级是「物料总账」，仓级多出来的部分无法判定归属，交给后续报表侧的台账对账去暴露。
