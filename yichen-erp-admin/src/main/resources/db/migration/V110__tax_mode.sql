-- ============================================
-- V110: 价税模式——单据级「含税 / 不含税」录入口径（M146）
-- 设计见 docs/tax-mode-design.md
--
-- 动机：M144（进项税）/ M145（销项税）把金额拆对了，但录入侧仍然只有一种口径——
--       真机 sales_order_item 76 行只有 1 行有 tax_rate（M145 样例）、金额合计 20,108,471 全含税；
--       全局算式 amount = quantity × price 说明 price 一律是**含税单价**，
--       于是按「净价 + 税」报价的业务员只能填含税价让系统倒算，事后无法自证录入口径。
--
-- 本迁移只加一列，不动历史数据、不改任何既有列语义（D1：amount 仍是含税合计）：
--   · INCLUSIVE（默认）= 价内，price 是含税单价，net = amount / (1 + r)     —— M144/M145 现状
--   · EXCLUSIVE        = 价外，price 是不含税单价，net = qty × price，tax = net × r，amount = net + tax
--   历史单据一律落 INCLUSIVE，与真机全部含税单价的现状一致，读取侧不需要兜底分支（D6）。
-- ============================================

-- 1) 单据头：一张单一个口径（D2）
ALTER TABLE purchase_order ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';

-- 2) 行快照：出库/入库行继承订单行、退货行继承来源行，
--    只存头就得每次回查上游，上游被改/删就断链（与 tax_rate 快照同理）
ALTER TABLE purchase_order_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE purchase_receive_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE purchase_return_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE pur_subcontract_receipt_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE sales_order_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';
ALTER TABLE sales_return_item ADD COLUMN IF NOT EXISTS tax_mode VARCHAR(12) NOT NULL DEFAULT 'INCLUSIVE';

-- 3) 取值约束（D10）：只允许两种口径，写错值应报参数错误而不是静默按含税处理
ALTER TABLE purchase_order DROP CONSTRAINT IF EXISTS ck_purchase_order_tax_mode;
ALTER TABLE purchase_order ADD CONSTRAINT ck_purchase_order_tax_mode
    CHECK (tax_mode IN ('INCLUSIVE', 'EXCLUSIVE'));
ALTER TABLE sales_order DROP CONSTRAINT IF EXISTS ck_sales_order_tax_mode;
ALTER TABLE sales_order ADD CONSTRAINT ck_sales_order_tax_mode
    CHECK (tax_mode IN ('INCLUSIVE', 'EXCLUSIVE'));

COMMENT ON COLUMN sales_order.tax_mode IS '价税模式（M146）：INCLUSIVE=价内(price 含税) / EXCLUSIVE=价外(price 不含税)';
COMMENT ON COLUMN purchase_order.tax_mode IS '价税模式（M146）：INCLUSIVE=价内(price 含税) / EXCLUSIVE=价外(price 不含税)';
