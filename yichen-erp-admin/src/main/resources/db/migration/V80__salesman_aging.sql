-- M84 应收按业务员：三处字段三种语义
--
-- 业务员复用 sys_user（不建 base_salesman 主数据表，避免同人两份档案）。
-- 三个字段不能混用：
--   base_customer.salesman_id   客户当前归属 —— 只用于新单默认带出
--   sales_order.salesman_id     这单谁签的   —— 只用于生成应收时取快照
--   fin_receivable.salesman_id  这笔钱谁负责 —— 报表唯一口径，出库生成那一刻定格
--
-- 硬约束：客户改归属不回溯历史应收（历史事实不被主数据变更改写）。
-- 历史行一律 NULL = 未分派，不做任何回填（靠 remark 猜人是编数据）。

ALTER TABLE base_customer ADD COLUMN IF NOT EXISTS salesman_id BIGINT;
COMMENT ON COLUMN base_customer.salesman_id IS
    '归属业务员（sys_user.id）。只用于新单默认带出，不代表历史应收的归属（M84 D2）';

ALTER TABLE sales_order ADD COLUMN IF NOT EXISTS salesman_id BIGINT;
COMMENT ON COLUMN sales_order.salesman_id IS
    '签单人（sys_user.id）。应收生成时优先取它做快照（M84 D3）';

ALTER TABLE fin_receivable ADD COLUMN IF NOT EXISTS salesman_id BIGINT;
COMMENT ON COLUMN fin_receivable.salesman_id IS
    '业务员快照（sys_user.id），生成应收那一刻定格。报表按它归集，客户改归属不影响历史（M84 D4）。V80 之前的历史行为 NULL = 未分派';

-- 索引：按业务员分组的账龄走 salesman_id 聚合，与按往来单位查是不同路径
CREATE INDEX IF NOT EXISTS idx_base_customer_salesman
    ON base_customer (tenant_id, salesman_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_sales_order_salesman
    ON sales_order (tenant_id, salesman_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_receivable_salesman
    ON fin_receivable (tenant_id, salesman_id) WHERE deleted = FALSE;
