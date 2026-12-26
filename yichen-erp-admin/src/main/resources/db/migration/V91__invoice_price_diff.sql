-- M104 采购发票价差：发票金额与入库暂估额的差额进 1404 材料成本差异
-- 设计见 docs/invoice-price-diff-design.md

-- 1404 材料成本差异（ASSET，借增 = 超支；贷方余额 = 节约，报表上与 1471 同款直接相加即净值）
-- 种子租户与既有科目一致（tenant_id = 1，见 V11 / V72）
INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, cash_flow_category, status, deleted)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1404', '材料成本差异', 'ASSET', false, NULL, 'ENABLED', false
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1404' AND tenant_id = 1 AND deleted = false);

-- 本票自己的价差（正 = 发票高于入库、负 = 低于入库、0 = 未结清或无差异）
ALTER TABLE fin_invoice
    ADD COLUMN IF NOT EXISTS price_diff_amount NUMERIC(18, 4) NOT NULL DEFAULT 0;

COMMENT ON COLUMN fin_invoice.price_diff_amount IS 'M104 本票采购价差：结清时 发票累计额 − 暂估应付额；红字票取相反数，作废按本字段反向';
