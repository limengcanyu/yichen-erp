-- ============================================
-- V59: M51 利润表（损益表）所需的准则常用损益科目
--   纯种子，不改表结构、不加自动记账逻辑：
--   业务侧仍只往 6001/6401/6602/6711/5001/5002 记账，
--   这些科目先建成「可用的空格子」，会计做手工凭证（计提工资、付息、计提所得税）时才录得进去。
--
--   id 一律动态取号：
--     ① 不写死 id（坑 48：M39 已占用 137~140 的教训，V35 写死 6 号是历史遗留，不再模仿）
--     ② 一行一条 INSERT ... VALUES（坑 56：一条语句插多行 + 同一个子查询会让每行算出同一个号）
--     ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
-- ============================================

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6051', '其他业务收入', 'INCOME', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6051' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6111', '投资收益', 'INCOME', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6111' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6117', '其他收益', 'INCOME', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6117' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6301', '营业外收入', 'INCOME', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6301' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6402', '其他业务成本', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6402' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6403', '税金及附加', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6403' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6601', '销售费用', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6601' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6603', '研发费用', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6603' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6604', '财务费用', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6604' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6801', '所得税费用', 'EXPENSE', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6801' AND tenant_id = 1 AND deleted = FALSE);
