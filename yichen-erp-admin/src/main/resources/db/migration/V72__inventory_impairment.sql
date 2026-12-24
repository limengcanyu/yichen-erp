-- ============================================
-- M73 存货跌价准备与可变现净值（V72）
--
-- 口径见 docs/inventory-impairment-design.md（D1–D17）：
--   · 账面成本走「流水累计净额」，与总账 1405 同源（D1），不用 inv_stock 台账口径
--   · 按物料单项计提，不允许盈利项抵亏损项（D3）
--   · 一张期间只允许一张有效单（D7，部分唯一索引）
--   · 计提/转回只出「一张」凭证：借 6702 / 贷 1471（D6）
--
-- 规矩（踩坑清单）：
--   ① 科目与权限 id 一律动态取号，不写死（坑 48）
--   ② 一行一条 INSERT ... SELECT，一条语句插多行会算出同一个号（坑 56）
--   ③ 幂等靠 NOT EXISTS，重复执行 0 行、不报错
--   ④ 子表必须冗余 doc_no / status / remark 三列：BaseEntity 映射列，缺了默认查询直接 500（坑 15）
-- ============================================

-- ---------------------------------------------------------------- 1) 科目
-- 1471 存货跌价准备：ASSET 类备抵科目。贷方余额在 subjectBalance 里是负数，
-- 与 1403/1405/… 相加即存货净值，机制与 1602 累计折旧完全一致（M39 C7 / M73 D11），不写特判。
-- 不配 cash_flow_category：备抵计提/转回都是非付现业务，不进直接法；间接法靠科目编码清单（D12）。
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '1471', '存货跌价准备', 'ASSET', 'ENABLED', FALSE
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '1471' AND tenant_id = 1 AND deleted = FALSE);

-- 6702 资产减值损失：EXPENSE 类损益科目，借方登记计提、贷方登记转回。
-- 同 1471，非付现 → 不配 cash_flow_item（间接法把它作为「无现金损益」自然加回）。
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM fin_account), 1, '6702', '资产减值损失', 'EXPENSE', 'ENABLED', FALSE
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE code = '6702' AND tenant_id = 1 AND deleted = FALSE);

-- ---------------------------------------------------------------- 2) 计提单头
CREATE TABLE IF NOT EXISTS fin_inventory_impairment (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,
    status              VARCHAR(16)   NOT NULL DEFAULT 'DRAFT',
    period              VARCHAR(7)    NOT NULL,
    as_of_date          DATE          NOT NULL,
    total_cost_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,
    total_nrv_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,
    required_provision  DECIMAL(18,4) NOT NULL DEFAULT 0,
    previous_provision  DECIMAL(18,4) NOT NULL DEFAULT 0,
    delta_amount        DECIMAL(18,4) NOT NULL DEFAULT 0,
    item_count          INTEGER       NOT NULL DEFAULT 0,
    skipped_count       INTEGER       NOT NULL DEFAULT 0,
    voucher_id          BIGINT,
    voucher_no          VARCHAR(32),
    posted_by           BIGINT,
    posted_time         TIMESTAMP,
    remark              VARCHAR(500),
    version             INTEGER       DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN       DEFAULT FALSE
);

COMMENT ON TABLE fin_inventory_impairment IS '存货跌价准备计提单（M73）：一期间一张，过账 借6702/贷1471（或反向转回）';
COMMENT ON COLUMN fin_inventory_impairment.status IS 'DRAFT 草稿 / POSTED 已记账 / CLOSED 已作废';
COMMENT ON COLUMN fin_inventory_impairment.as_of_date IS '期末日（期间最后一天），必须 <= 今天（D10）';
COMMENT ON COLUMN fin_inventory_impairment.required_provision IS '应有余额 = Σ 逐物料 max(0, 账面成本 − NRV)';
COMMENT ON COLUMN fin_inventory_impairment.previous_provision IS '生成时快照的 1471 贷方余额（记账前复核，不一致要重新生成）';
COMMENT ON COLUMN fin_inventory_impairment.delta_amount IS 'required − previous：>0 计提，<0 转回，=0 不出凭证';
COMMENT ON COLUMN fin_inventory_impairment.skipped_count IS '取不到估计售价而跳过的物料数（D5）';

-- 一张期间只允许一张有效单：作废（CLOSED）释放期间，POSTED 锁死该期间（D7）
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_impairment_period
    ON fin_inventory_impairment (tenant_id, period)
    WHERE deleted = FALSE AND status <> 'CLOSED';
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_impairment_doc ON fin_inventory_impairment (doc_no);

-- ---------------------------------------------------------------- 3) 计提单行（逐物料）
CREATE TABLE IF NOT EXISTS fin_inventory_impairment_item (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32),
    status              VARCHAR(16)   DEFAULT 'NORMAL',
    impairment_id       BIGINT        NOT NULL,
    material_id         BIGINT        NOT NULL,
    material_code       VARCHAR(64),
    material_name       VARCHAR(200),
    unit                VARCHAR(16),
    category            VARCHAR(64),
    qty                 DECIMAL(18,4) NOT NULL DEFAULT 0,
    unrestricted_qty    DECIMAL(18,4) NOT NULL DEFAULT 0,
    cost_amount         DECIMAL(18,4) NOT NULL DEFAULT 0,
    cost_price          DECIMAL(18,4) NOT NULL DEFAULT 0,
    estimated_price     DECIMAL(18,4) NOT NULL DEFAULT 0,
    price_source        VARCHAR(16),
    selling_expense     DECIMAL(18,4) NOT NULL DEFAULT 0,
    tax_amount          DECIMAL(18,4) NOT NULL DEFAULT 0,
    further_cost        DECIMAL(18,4) NOT NULL DEFAULT 0,
    nrv_price           DECIMAL(18,4) NOT NULL DEFAULT 0,
    nrv_amount          DECIMAL(18,4) NOT NULL DEFAULT 0,
    impairment_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,
    remark              VARCHAR(500),
    version             INTEGER       DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN       DEFAULT FALSE
);

COMMENT ON TABLE fin_inventory_impairment_item IS '存货跌价计提明细（M73）：逐物料，跨仓跨批合计';
COMMENT ON COLUMN fin_inventory_impairment_item.qty IS '期末结存数量（全桶：含 UNRESTRICTED/QC/BLOCKED）';
COMMENT ON COLUMN fin_inventory_impairment_item.unrestricted_qty IS '非限制量，仅展示、不参与计提（D2）';
COMMENT ON COLUMN fin_inventory_impairment_item.cost_amount IS '账面成本（流水累计净额，与总账 1405 同源，D1）';
COMMENT ON COLUMN fin_inventory_impairment_item.price_source IS 'MANUAL 手工 / SALE_PRICE 主数据 / DEAL_AVG 近12月加权均价 / DEAL_LAST 最近成交（D5）';
COMMENT ON COLUMN fin_inventory_impairment_item.nrv_price IS 'NRV 单价 = 估计售价 − 销售费用 − 税费 − 至完工成本（D4）';
COMMENT ON COLUMN fin_inventory_impairment_item.impairment_amount IS 'max(0, cost_amount − nrv_amount)，不出现负数行（D3/D15）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_impairment_item
    ON fin_inventory_impairment_item (tenant_id, impairment_id, material_id)
    WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_impairment_item_head ON fin_inventory_impairment_item (impairment_id);

-- ---------------------------------------------------------------- 4) 权限（菜单 + 记账按钮）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '存货跌价', 'fin:impairment', 'MENU', '/finance/impairment', 61
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:impairment');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'fin:impairment' AND deleted = FALSE LIMIT 1),
       '计提记账', 'fin:impairment:post', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:impairment:post');

-- ADMIN 角色获得新权限（幂等）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'fin:impairment%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
