-- ============================================
-- V60: M53 会计科目体系补全（26 → 48 个科目）
--
--   纯种子，不改表结构、不加任何自动记账逻辑。
--   新增科目余额恒为 0，只给「手工凭证」与「期初余额录入」提供可选项；
--   业务侧何时接预付/工资/税费是独立需求（见 docs/chart-of-accounts-design.md D1）。
--
--   id 一律动态取号，规矩同 V59：
--     ① 不写死 id（坑 48：M39 已占用号段的教训）
--     ② 一行一条 INSERT ... SELECT（坑 56：一条语句插多行会让每行算出同一个号）
--     ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
--
--   现金流归类（坑 71 的延续）：
--     · 方向单一的科目才配 cash_flow_item，双向科目（借款/票据/其他应收付）留空
--       ——CashFlowService.classify 用「单一 item + 带符号金额」，配单项一定把借入与偿还混成一行
--     · is_cash 只给现金等价物（1012 其他货币资金）
-- ============================================

-- ---------------------------------------------------------------- 资产 · 流动资产
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1012', '其他货币资金', 'ASSET', 'ENABLED', TRUE
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1012' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1101', '交易性金融资产', 'ASSET', 'ENABLED', FALSE, 'INVESTING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1101' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1121', '应收票据', 'ASSET', 'ENABLED', FALSE, 'OPERATING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1121' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1123', '预付账款', 'ASSET', 'ENABLED', FALSE, 'OPERATING', '购买商品、接受劳务支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1123' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1221', '其他应收款', 'ASSET', 'ENABLED', FALSE, 'OPERATING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1221' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1403', '原材料', 'ASSET', 'ENABLED', FALSE, 'OPERATING', '购买商品、接受劳务支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1403' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1406', '发出商品', 'ASSET', 'ENABLED', FALSE, 'OPERATING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1406' AND tenant_id = 1 AND deleted = FALSE);

-- ---------------------------------------------------------------- 资产 · 非流动资产
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1604', '在建工程', 'ASSET', 'ENABLED', FALSE, 'INVESTING', '购建固定资产、无形资产和其他长期资产支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1604' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1701', '无形资产', 'ASSET', 'ENABLED', FALSE, 'INVESTING', '购建固定资产、无形资产和其他长期资产支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1701' AND tenant_id = 1 AND deleted = FALSE);

-- 1702 是 1701 的备抵科目：报表与 1701 相加列净值，方向同 1602
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1702', '累计摊销', 'ASSET', 'ENABLED', FALSE, 'INVESTING', '购建固定资产、无形资产和其他长期资产支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1702' AND tenant_id = 1 AND deleted = FALSE);

-- 1801 摊销不涉及现金流，不配活动类别（否则会把它错归进某一节）
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1801', '长期待摊费用', 'ASSET', 'ENABLED', FALSE
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1801' AND tenant_id = 1 AND deleted = FALSE);

-- ---------------------------------------------------------------- 负债 · 流动负债
-- 2001 借入 / 偿还双向，item 留空（配单项会把两行显成一行净额）
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2001', '短期借款', 'LIABILITY', 'ENABLED', FALSE, 'FINANCING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2001' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2201', '应付票据', 'LIABILITY', 'ENABLED', FALSE, 'OPERATING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2201' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2203', '预收账款', 'LIABILITY', 'ENABLED', FALSE, 'OPERATING', '销售商品、提供劳务收到的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2203' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2211', '应付职工薪酬', 'LIABILITY', 'ENABLED', FALSE, 'OPERATING', '支付给职工以及为职工支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2211' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2221', '应交税费', 'LIABILITY', 'ENABLED', FALSE, 'OPERATING', '支付的各项税费'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2221' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2241', '其他应付款', 'LIABILITY', 'ENABLED', FALSE, 'OPERATING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2241' AND tenant_id = 1 AND deleted = FALSE);

-- ---------------------------------------------------------------- 负债 · 非流动负债
-- 2401 政府补助：与资产相关的补助分期转入损益，也可能纯补偿费用，方向不唯一，不配活动类别
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2401', '递延收益', 'LIABILITY', 'ENABLED', FALSE
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2401' AND tenant_id = 1 AND deleted = FALSE);

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '2501', '长期借款', 'LIABILITY', 'ENABLED', FALSE, 'FINANCING'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '2501' AND tenant_id = 1 AND deleted = FALSE);

-- ---------------------------------------------------------------- 所有者权益
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '4002', '资本公积', 'EQUITY', 'ENABLED', FALSE, 'FINANCING', '吸收投资收到的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '4002' AND tenant_id = 1 AND deleted = FALSE);

-- 4101 盈余公积是利润内部结转，不涉及现金流
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '4101', '盈余公积', 'EQUITY', 'ENABLED', FALSE
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '4101' AND tenant_id = 1 AND deleted = FALSE);

-- ---------------------------------------------------------------- 成本类
-- 5101 制造费用：月末结转 5001，余额应为 0；报表按「编码 5 开头」归入存货（与 5001/5002 同口径）
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '5101', '制造费用', 'EXPENSE', 'ENABLED', FALSE, 'OPERATING', '购买商品、接受劳务支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '5101' AND tenant_id = 1 AND deleted = FALSE);

-- ============================================
-- 补配既有科目的现金流项目名
--   只更新 item 为空的行（不覆盖已配好的），幂等
--   6601/6602/6603 是「付现费用的对方行」，归「支付其他与经营活动有关的现金」
--   6051/6402 与其他业务收支配同主业
--   6604 财务费用（手续费 vs 利息）、6711 营业外支出（捐赠/罚款方向不一）保持留空
-- ============================================
-- 注意：V59 只种了 category，没种 cash_flow_category（真机 6601/6602/6603 的该列是 NULL），
-- 所以这里必须「一起设 category 和 item」，不能只靠 category 条件筛行——第一版就因此 0 行命中
UPDATE fin_account SET cash_flow_category = 'OPERATING', cash_flow_item = '支付其他与经营活动有关的现金'
WHERE tenant_id = 1 AND deleted = FALSE AND code IN ('6601', '6602', '6603')
  AND cash_flow_item IS NULL;

UPDATE fin_account SET cash_flow_category = 'OPERATING', cash_flow_item = '销售商品、提供劳务收到的现金'
WHERE tenant_id = 1 AND deleted = FALSE AND code = '6051' AND cash_flow_item IS NULL;

UPDATE fin_account SET cash_flow_category = 'OPERATING', cash_flow_item = '购买商品、接受劳务支付的现金'
WHERE tenant_id = 1 AND deleted = FALSE AND code = '6402' AND cash_flow_item IS NULL;
