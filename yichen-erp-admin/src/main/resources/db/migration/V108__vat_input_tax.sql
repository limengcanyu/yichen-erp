-- ============================================
-- V108: 增值税一期——采购进项税与价税分离（M144）
-- 设计见 docs/vat-input-tax-design.md
--
-- 动机：全系统没有任何税额承载点。既有金额是「价税合计」口径（入库=应付=发票同额），
--       于是 1405 存货按含税价记账（真机 35 行入库 64195.30 按 13% 反算，虚高约 7386.18），
--       2221 应交税费全库借方 0 条 / 贷方 0 条 —— 从未记过一次账，报税只能线下手算。
--
-- 本迁移只加列与科目，不动历史数据（D1：历史行 net/tax 留 NULL，读取侧按「税 0、净额=合计」兜底）：
--   · amount 语义保持不变（仍是价税合计），所以应付/账龄/结算/资金计划一行代码都不用改
--   · net_amount = 不含税金额、tax_amount = 税额，两者相加必须等于 amount（D4）
-- ============================================

-- 1) 物料默认税率（D2）：空 = 未维护（按 0 处理），0.1300 = 13%
ALTER TABLE base_material ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);

-- 2) 采购订单行：税率快照 + 净额/税额（订单不记账，但页面要显示税额）
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 3) 采购入库行：税率继承订单行快照（无订单时取物料默认），凭证按它拆
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 4) 采购退货行：税率必须继承**来源入库行**（不重新取物料当前值，D13）
ALTER TABLE purchase_return_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE purchase_return_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE purchase_return_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 5) 委外收货行：只有加工费涉税，按成品物料税率拆（组件成本是我方发出去的物料，不涉税）
ALTER TABLE pur_subcontract_receipt_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE pur_subcontract_receipt_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE pur_subcontract_receipt_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);
-- 委外退料（pur_subcontract_return_item）不涉税：退的是我方发出去的组件，没有价款与发票，不加列

-- 6) 应付：amount 仍是含税合计（D7），净额/税额只供分析，不参与结算与账龄
ALTER TABLE fin_payable ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE fin_payable ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 7) 增值税明细科目（D6）：2221 保留为父级、不直接记账
--    动态取号（坑 48/56：写死 id 会撞已占号段且静默 0 行）
INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-01', '应交增值税-进项税额',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-01' AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, is_cash, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221-02', '应交增值税-销项税额',
       'LIABILITY', FALSE, 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221-02' AND deleted = FALSE);
