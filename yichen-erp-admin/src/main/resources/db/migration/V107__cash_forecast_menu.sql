-- ============================================
-- V107: 资金计划（未来现金头寸预测，M143）
-- 设计见 docs/cash-forecast-design.md
--
-- 动机：所有「未来要收/要付」的数据都在库里（未结应收/应付、票据到期、现金余额），
--       但没有任何一处按时间轴摆在一起。CashFlow.vue 是历史现金流量表（M52）。
--       真机 2027-01-20 单张应付 60000，而现金只有 2893.10——不看这张表没人知道那天要筹 5.7 万。
--
-- 本迁移只加权限与菜单（D11）：数据全部从既有表算出来，不建快照表
-- （建了就要跟随结算/票据动作重算，坑 62）。
-- ============================================

-- 权限一行一条 INSERT + 动态取号（坑 48/56：按文档旧号段推算会撞已占号段且静默 0 行）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       COALESCE((SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1), 0),
       '资金计划', 'fin:cashforecast', 'MENU', '/finance/cash-forecast', 70
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:cashforecast' AND deleted = FALSE);

-- 页面只读、无写操作，所以只有一个权限码（D12）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code = 'fin:cashforecast'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
