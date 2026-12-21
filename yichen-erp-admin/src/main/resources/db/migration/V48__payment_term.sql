-- ============================================
-- V48: 往来账期（Payment Term）
--      账龄表早已存在（AnalysisService.aging），但 due_date 一直是
--      「业务日 + 30 天」硬编码，导致客户真实账期无法表达、账龄四档逾期恒为 0。
--      这里给账期一个落点：往来方一个默认天数 + 订单级可覆盖。
-- ============================================

-- 1. 客户 / 供应商账期（天数，0 = 现结）
--    NOT NULL DEFAULT 30 有意不留「空」语义：迁移后不主动改数据，
--    行为与迁移前的硬编码 30 天完全一致；0 明确表示「货到即付」。
ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS credit_days INT NOT NULL DEFAULT 30;
ALTER TABLE base_supplier ADD COLUMN IF NOT EXISTS credit_days INT NOT NULL DEFAULT 30;
COMMENT ON COLUMN base_customer.credit_days IS '账期天数（0=现结），生成应收时 due_date = 出库日 + 该值';
COMMENT ON COLUMN base_supplier.credit_days IS '账期天数（0=现结），生成应付时 due_date = 入库日 + 该值';

-- 2. 订单级覆盖（可空 = 用往来方账期）
--    可空而不给默认值，是为了区分「未覆盖」与「显式指定 30」：
--    前者跟随往来方账期变化，后者钉死 30。
ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS payment_days INT;
ALTER TABLE purchase_order ADD COLUMN IF NOT EXISTS payment_days INT;
COMMENT ON COLUMN sales_order.payment_days IS '账期天数，覆盖客户默认；NULL=用客户账期';
COMMENT ON COLUMN purchase_order.payment_days IS '账期天数，覆盖供应商默认；NULL=用供应商账期';
