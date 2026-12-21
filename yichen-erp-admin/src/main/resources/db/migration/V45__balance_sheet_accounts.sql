-- ============================================
-- M35-A 资产负债表（V45）
--
-- 资产负债表本身**不建表、不加权限**：行定义写死在
--   BalanceSheetService 的静态列表里，数据全部由
--   FinanceService.subjectBalance(null, asOf) 现算（M34 已是三段式）。
--
-- 本迁移只补两个权益科目，否则报表里「所有者权益」只有一行「本年利润」，
-- 连实收资本都没有，出不了像样的报表：
--   4001 实收资本（对标 SAP SKB1 / Odoo equity）
--   4104 未分配利润（年末 4103 → 4104 结转的落点，M35-B 会用）
-- 两个科目码没有任何代码引用（自动记账只用 1405/2202/1122/6001/6401/5001/4103），加它们零风险。
--
-- 权限复用 fin:report（科目余额表 + 利润表已共用这一个码，报表只读不另开 BUTTON）。
--
-- 设计见 docs/balance-sheet-design.md
-- ============================================

-- 1. 补两个权益科目（id 10/11，真库 fin_account max(id) = 9）
INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT 10, 1, '4001', '实收资本', 'EQUITY', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 10 OR code = '4001');

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT 11, 1, '4104', '未分配利润', 'EQUITY', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 11 OR code = '4104');
