-- ============================================
-- M34 期初余额录入（V44）
--
-- 期初余额在业务上就是「账套启用日之前的累计余额」，落地方式是一张
--   biz_type = 'OPENING'、biz_id = 0、voucher_date = 启用期间首日 - 1 天
-- 的普通凭证，靠 uk_fin_voucher_biz (tenant_id, biz_type, biz_id) WHERE deleted = FALSE
-- 保证「一套账只有一张期初」，因此本迁移**不建表、不改表结构**，只做两件事：
--   1. 补两个最常用的资产科目（1001 库存现金 / 1002 银行存款），
--      否则期初只能录库存与往来、连现金都没有，功能不可用；
--      这两个科目码没有任何代码引用（自动记账用的是 1405/2202/1122/6001/6401），加它们零风险。
--   2. 权限两档：fin:opening（菜单）/ fin:opening:write（录入与重建）。
--
-- 设计见 docs/opening-balance-design.md
-- ============================================

-- 1. 补两个资产科目（id 8/9，真库 fin_account max(id) = 7）
INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT 8, 1, '1001', '库存现金', 'ASSET', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 8 OR code = '1001');

INSERT INTO fin_account (id, tenant_id, code, name, category, status)
SELECT 9, 1, '1002', '银行存款', 'ASSET', 'ENABLED'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 9 OR code = '1002');

-- 2. 权限：菜单 134 + 录入按钮 135（parent 均为 100 财务，真库 sys_permission max(id) = 133）
INSERT INTO sys_permission (id, parent_id, name, code, type, path)
SELECT 134, 100, '期初余额', 'fin:opening', 'MENU', 'finance/opening'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 134 OR code = 'fin:opening');

INSERT INTO sys_permission (id, parent_id, name, code, type, path)
SELECT 135, 134, '录入期初', 'fin:opening:write', 'BUTTON', NULL
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 135 OR code = 'fin:opening:write');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.code IN ('fin:opening', 'fin:opening:write')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
