-- ============================================
-- V47: 现金流量表（直接法）——科目上加现金流归类
-- 设计见 docs/cash-flow-design.md
--
-- 不建表：现金科目与现金流项目都是「科目属性」，挂在 fin_account 上；
-- 报表按「含现金科目的凭证 → 对方科目归类 → 金额占比拆项目」现算，不落快照。
-- 分类挂非现金科目，现金科目本身不配项目（方向由 cashNet 决定）。
-- ============================================

ALTER TABLE fin_account ADD COLUMN IF NOT EXISTS is_cash BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE fin_account ADD COLUMN IF NOT EXISTS cash_flow_category VARCHAR(16);
ALTER TABLE fin_account ADD COLUMN IF NOT EXISTS cash_flow_item VARCHAR(64);

COMMENT ON COLUMN fin_account.is_cash IS '是否现金及现金等价物（1001/1002 等），现金流量表据此识别现金流';
COMMENT ON COLUMN fin_account.cash_flow_category IS '现金流活动类别 OPERATING/INVESTING/FINANCING（仅非现金科目，NULL=不参与）';
COMMENT ON COLUMN fin_account.cash_flow_item IS '现金流量表项目名（如「销售商品、提供劳务收到的现金」）';

-- ---------- 现金科目 ----------
UPDATE fin_account SET is_cash = TRUE WHERE code IN ('1001', '1002');

-- ---------- 非现金科目归类（按 code 匹配，不写死 id；已有值不覆盖） ----------
UPDATE fin_account SET cash_flow_category = 'OPERATING', cash_flow_item = '销售商品、提供劳务收到的现金'
WHERE code IN ('1122', '6001') AND cash_flow_category IS NULL;

UPDATE fin_account SET cash_flow_category = 'OPERATING', cash_flow_item = '购买商品、接受劳务支付的现金'
WHERE code IN ('1405', '2202', '6401') AND cash_flow_category IS NULL;

UPDATE fin_account SET cash_flow_category = 'FINANCING', cash_flow_item = '吸收投资收到的现金'
WHERE code = '4001' AND cash_flow_category IS NULL;

-- 4103 本年利润 / 4104 未分配利润 / 5001 生产成本差异 不配归类：
-- 结转与成本重估凭证里不会出现现金科目，配了反而误导。
