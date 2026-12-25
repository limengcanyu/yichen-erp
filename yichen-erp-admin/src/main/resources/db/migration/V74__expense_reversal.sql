-- ============================================
-- M78 期间费用报销单红冲联动（V74）
--
-- 口径见 docs/expense-reversal-design.md：
--   · 新增终态 REVERSED，红冲不改写原期间、另出反向凭证（§5-①②）
--   · 三个形态：UNPAID 未付款 1 张 / UNPAID 已付款 2 张 / CASH·BANK 1 张，
--     张数由「原本有几张凭证」决定（pay_voucher_id 是否为空），不是由状态决定（§3.1）
--   · 6 个留痕列：两张红冲凭证 + 红冲日期 + 原因（原因必填，谁批准凭什么）
--
-- 规矩（踩坑清单）：
--   ① 权限 id 一律动态取号，不写死（坑 48）
--   ② 一行一条 INSERT，同一条语句插多行会算出同一个号（坑 56）
--   ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
--   ④ 已有迁移不得修改内容（checksum 冲突会让启动直接失败），只能新加版本（坑 48）
-- ============================================

-- ---------------------------------------------------------------- 1) 红冲留痕列
ALTER TABLE fin_expense_claim
    ADD COLUMN IF NOT EXISTS reverse_voucher_id     BIGINT,
    ADD COLUMN IF NOT EXISTS reverse_voucher_no     VARCHAR(32),
    ADD COLUMN IF NOT EXISTS reverse_pay_voucher_id BIGINT,
    ADD COLUMN IF NOT EXISTS reverse_pay_voucher_no VARCHAR(32),
    ADD COLUMN IF NOT EXISTS reversed_date          DATE,
    ADD COLUMN IF NOT EXISTS reverse_reason         VARCHAR(200);

COMMENT ON COLUMN fin_expense_claim.reverse_voucher_id IS
    '费用红冲凭证（biz_type=EXPENSE_CLAIM_REVERSAL）：借原贷方科目 / 贷各费用明细科目（M78）';
COMMENT ON COLUMN fin_expense_claim.reverse_voucher_no IS
    '费用红冲凭证号（列表与详情展示用，避免二次查询 fin_voucher）';
COMMENT ON COLUMN fin_expense_claim.reverse_pay_voucher_id IS
    '付款红冲凭证（biz_type=EXPENSE_PAYMENT_REVERSAL）：只有 UNPAID 已付款的单才有，判据是 pay_voucher_id 非空（M78 §5-④）';
COMMENT ON COLUMN fin_expense_claim.reverse_pay_voucher_no IS
    '付款红冲凭证号；CASH/BANK 单审核时已付现、只有一张凭证，本列必为空';
COMMENT ON COLUMN fin_expense_claim.reversed_date IS
    '红冲日期 = 红冲当天，不是 claim_date：红冲是「今天记一笔反向分录」，不重述历史期间（M78 §5-②）';
COMMENT ON COLUMN fin_expense_claim.reverse_reason IS
    '红冲原因（必填，≤200 字）：谁批准、凭什么，对标 SAP FB08 的 reversal reason';

-- status 注释补 REVERSED（列定义不变，只改注释）
COMMENT ON COLUMN fin_expense_claim.status IS
    'DRAFT 草稿 / SUBMITTED 待审批 / APPROVED 已审核待付款 / PAID 已付款 / REJECTED 已驳回 / REVERSED 已红冲（终态，M78）';

-- ---------------------------------------------------------------- 2) 权限：红冲按钮
-- 不加 MENU：红冲入口在既有「费用报销」页的行操作里，路由与手写侧栏都不用动（坑 49 第三处不适用）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:expense' AND deleted = FALSE LIMIT 1),
       '报销红冲', 'fin:expense:reverse', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:expense:reverse');

-- ADMIN 角色获得新权限（幂等；动态取号 + ROW_NUMBER，坑 48）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code = 'fin:expense:reverse'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
