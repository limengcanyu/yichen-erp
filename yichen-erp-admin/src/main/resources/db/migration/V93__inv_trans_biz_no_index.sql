-- V93: MES↔ERP 出入库对账（M106）
-- 开放接口 /open/v1/inventory/transactions 按业务单号批量查流水，biz_no 上原无索引（只有 (biz_type, biz_id)），
-- 不建索引会按租户全表扫。biz_no 就是 MES 推送时的 externalNo（领料单号 / 退料单号 / 工单号）。

CREATE INDEX IF NOT EXISTS idx_inv_trans_biz_no ON inv_transaction (tenant_id, biz_no);

COMMENT ON INDEX idx_inv_trans_biz_no IS 'M106：按业务单号反查流水（MES 对账 / 跨系统溯源）';
