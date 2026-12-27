-- M113：库存日结快照细化到仓库维度
-- 背景：inv_stock_daily 只有 (tenant, material, date) = 跨仓合计，回答不了「哪个仓压了多少货」。
-- 方案：新表并存，不改造老表（老表被周转报表消费，加 warehouse_id 会让唯一键与聚合口径同时变味）。
-- 不变量：任一 (日期, 物料) 上 Σ_wh.quantity == daily.quantity、Σ_wh.stock_value == daily.stock_value。
-- 历史数据不回填：仓级快照由「变动即捕获 + 查询时按流水回补」积累，与物料级同一套行为。
CREATE TABLE inv_stock_daily_wh (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    warehouse_id BIGINT NOT NULL,
    material_id  BIGINT NOT NULL,
    stat_date    DATE NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 该仓当天非限制结存
    qc_qty       DECIMAL(18,4) NOT NULL DEFAULT 0,
    blocked_qty  DECIMAL(18,4) NOT NULL DEFAULT 0,
    stock_value  DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 三状态共同承担成本
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_stock_daily_wh ON inv_stock_daily_wh (tenant_id, warehouse_id, material_id, stat_date);
CREATE INDEX idx_inv_stock_daily_wh_date ON inv_stock_daily_wh (tenant_id, warehouse_id, stat_date);
COMMENT ON TABLE inv_stock_daily_wh IS '库存日结快照·仓库维度（与 inv_stock_daily 的物料级并行，Σ仓 == 物料级）';
