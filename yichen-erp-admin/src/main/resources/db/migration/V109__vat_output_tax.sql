-- ============================================
-- V109: 增值税二期——销售销项税与价税分离收口（M145）
-- 设计见 docs/vat-output-tax-design.md
--
-- 动机：M144 之后采购入库成本已是净额，而销售收入仍是含税口径 ——
--       真机 2221-02 应交增值税-销项税额借方 0 条 / 贷方 0 条（从未记过一次），
--       33 张已审核销售出库行金额合计 20,005,540.0000 全部含税，
--       M140 销售毛利因此「成本净额 + 收入含税」，系统性高估一个税点。
--
-- 本迁移只加列，不动历史数据（D1：历史行 net/tax 留 NULL，读取侧按「税 0、净额=合计」兜底）：
--   · amount 语义保持不变（仍是价税合计），所以应收/账龄/信用敞口/资金计划/结算一行代码都不用改
--   · net_amount = 不含税金额、tax_amount = 税额，两者相加必须等于 amount（D4，复用 TaxSplit）
--   · 不新增科目（2221-02 已在 V108）、不新增权限码（D11）
-- ============================================

-- 1) 销售订单行：税率快照 + 净额/税额（订单不记账，但页面要显示税额）
--    税率来源 base_material.tax_rate（D2），请求显式给值优先
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 2) 销售出库行：税率继承订单行快照（不重新取物料当前值），凭证按它把收入拆三行
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 3) 销售退货行：税率必须继承**来源出库行**（D6，与采购退货同理）
ALTER TABLE sales_return_item ADD COLUMN IF NOT EXISTS tax_rate DECIMAL(6, 4);
ALTER TABLE sales_return_item ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE sales_return_item ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);

-- 4) 应收：amount 仍是含税合计（D7），净额/税额只供分析，不参与结算、账龄、信用敞口
--    退货冲减时两列必须同步回减，否则 net + tax <> amount（M144 真机坑 265）
ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS net_amount DECIMAL(18, 4);
ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS tax_amount DECIMAL(18, 4);
