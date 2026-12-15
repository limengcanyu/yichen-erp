-- 库存日结快照：按物料+日期保存日终结存数量与金额，为经营分析提供准确的平均库存
-- （此前周转率用"当前库存金额"作分母，只是近似口径）
CREATE TABLE inv_stock_daily (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    material_id  BIGINT NOT NULL,
    stat_date    DATE NOT NULL,
    quantity     DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 日终结存数量（跨仓合计）
    stock_value  DECIMAL(18,4) NOT NULL DEFAULT 0,  -- 日终结存金额 = Σ(数量 × 移动加权成本)
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_inv_stock_daily ON inv_stock_daily (tenant_id, material_id, stat_date);
CREATE INDEX idx_inv_stock_daily_date ON inv_stock_daily (tenant_id, stat_date);
COMMENT ON TABLE inv_stock_daily IS '库存日结快照（物料+日期，日终结存数量与金额）';
