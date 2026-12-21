-- M39 固定资产：资产卡片 + 月度折旧明细 + 科目/权限种子
-- 设计见 docs/fixed-asset-design.md

-- ============================================================
-- 1. 资产卡片（一物一卡，无数量列）
-- ============================================================
CREATE TABLE fin_asset (
    id                       BIGINT PRIMARY KEY,
    tenant_id                BIGINT NOT NULL DEFAULT 0,
    doc_no                   VARCHAR(40) NOT NULL,          -- FA+yyyyMMdd+3位
    status                   VARCHAR(32) NOT NULL DEFAULT 'DRAFT',  -- DRAFT / IN_USE / DISPOSED
    version                  INT DEFAULT 0,
    created_by               BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by               BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted                  BOOLEAN DEFAULT FALSE,
    remark                   VARCHAR(500),
    asset_name               VARCHAR(200) NOT NULL,
    asset_category           VARCHAR(32) NOT NULL,          -- HOUSE/MACHINE/VEHICLE/ELECTRONIC/FURNITURE/OTHER
    spec                     VARCHAR(200),
    dept_id                  BIGINT,
    dept_name                VARCHAR(100),                  -- 部门名快照（finance 不依赖 system）
    location                 VARCHAR(200),
    acquire_type             VARCHAR(32) NOT NULL DEFAULT 'PURCHASE',  -- PURCHASE/SELF_BUILT/INVEST/DONATE（C8 仅描述）
    acquire_date             DATE NOT NULL,
    in_service_date          DATE,                          -- 启用时写入
    original_value           DECIMAL(18,4) NOT NULL,
    residual_rate            DECIMAL(8,4) NOT NULL DEFAULT 0.0500,
    residual_value           DECIMAL(18,4),                 -- 启用时定格（C3）
    useful_life_months       INT NOT NULL,
    depreciation_method      VARCHAR(32) NOT NULL DEFAULT 'STRAIGHT_LINE',  -- C2 只支持直线法
    monthly_depreciation     DECIMAL(18,4),                 -- 启用时定格（C3）
    accumulated_depreciation DECIMAL(18,4) NOT NULL DEFAULT 0,
    net_book_value           DECIMAL(18,4),                 -- 启用时=原值，计提后递减
    supplier_id              BIGINT,
    supplier_name            VARCHAR(200),
    voucher_no               VARCHAR(40),                   -- 购入凭证号快照
    disposal_date            DATE,
    disposal_type            VARCHAR(32),                   -- C6 只 SCRAP
    disposal_voucher_no      VARCHAR(40),
    external_no              VARCHAR(64)                    -- 对接映射位
);

COMMENT ON TABLE fin_asset IS '固定资产卡片（M39）';
COMMENT ON COLUMN fin_asset.doc_no IS '资产编号 FA+yyyyMMdd+3位';
COMMENT ON COLUMN fin_asset.residual_value IS '残值，启用时按原值×残值率定格';
COMMENT ON COLUMN fin_asset.monthly_depreciation IS '月折旧额，(原值-残值)/使用月数，启用时定格';
COMMENT ON COLUMN fin_asset.accumulated_depreciation IS '累计折旧，反计提会回滚';
COMMENT ON COLUMN fin_asset.net_book_value IS '净值 = 原值 - 累计折旧';

CREATE UNIQUE INDEX uk_fin_asset_doc_no ON fin_asset (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_fin_asset_status ON fin_asset (tenant_id, status);
CREATE INDEX idx_fin_asset_category ON fin_asset (tenant_id, asset_category);

-- ============================================================
-- 2. 月度折旧明细（一资产一期间一行）
-- ============================================================
CREATE TABLE fin_asset_depreciation (
    id                    BIGINT PRIMARY KEY,
    tenant_id             BIGINT NOT NULL DEFAULT 0,
    doc_no                VARCHAR(64) NOT NULL,             -- {资产编号}-{期间}
    status                VARCHAR(16) NOT NULL DEFAULT 'POSTED',
    version               INT DEFAULT 0,
    created_by            BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by            BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted               BOOLEAN DEFAULT FALSE,
    remark                VARCHAR(500),
    asset_id              BIGINT NOT NULL,
    asset_doc_no          VARCHAR(40) NOT NULL,             -- 快照，列表不用关联查询
    asset_name            VARCHAR(200) NOT NULL,
    period                VARCHAR(7) NOT NULL,              -- yyyy-MM
    depreciation_amount   DECIMAL(18,4) NOT NULL,
    accumulated_after     DECIMAL(18,4) NOT NULL,
    net_book_value_after  DECIMAL(18,4) NOT NULL,
    voucher_no            VARCHAR(40)
);

COMMENT ON TABLE fin_asset_depreciation IS '固定资产月度折旧明细（M39）';
COMMENT ON COLUMN fin_asset_depreciation.period IS '会计期间 yyyy-MM';
COMMENT ON COLUMN fin_asset_depreciation.depreciation_amount IS '本期折旧额，最后一期取剩余应提补差';

-- 反计提走逻辑删除，所以唯一索引必须带 deleted 条件（否则重提撞索引，同 M33 的坑）
CREATE UNIQUE INDEX uk_fin_asset_dep_period
    ON fin_asset_depreciation (tenant_id, asset_id, period) WHERE deleted = FALSE;
CREATE INDEX idx_fin_asset_dep_period ON fin_asset_depreciation (tenant_id, period);

-- ============================================================
-- 3. 科目种子（4 个，WHERE NOT EXISTS 兜重复）
-- ============================================================
INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT 12, 1, '1601', '固定资产', 'ASSET', 'ENABLED', FALSE, 'INVESTING', '购建固定资产、无形资产和其他长期资产支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 12 OR code = '1601');

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT 13, 1, '1602', '累计折旧', 'ASSET', 'ENABLED', FALSE, 'INVESTING', '购建固定资产、无形资产和其他长期资产支付的现金'
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 13 OR code = '1602');

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT 14, 1, '6602', '管理费用', 'EXPENSE', 'ENABLED', FALSE, 'OPERATING', NULL
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 14 OR code = '6602');

INSERT INTO fin_account (id, tenant_id, code, name, category, status, is_cash, cash_flow_category, cash_flow_item)
SELECT 15, 1, '6711', '营业外支出', 'EXPENSE', 'ENABLED', FALSE, 'OPERATING', NULL
WHERE NOT EXISTS (SELECT 1 FROM fin_account WHERE id = 15 OR code = '6711');

-- ============================================================
-- 4. 权限种子（137 菜单 / 138 卡片写 / 139 计提 / 140 处置）
-- ============================================================
INSERT INTO sys_permission (id, parent_id, name, code, type, path)
SELECT 137, 100, '固定资产', 'fin:asset', 'MENU', 'finance/assets'
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 137 OR code = 'fin:asset');

INSERT INTO sys_permission (id, parent_id, name, code, type, path)
SELECT 138, 137, '资产卡片维护', 'fin:asset:write', 'BUTTON', NULL
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 138 OR code = 'fin:asset:write');

INSERT INTO sys_permission (id, parent_id, name, code, type, path)
SELECT 139, 137, '计提折旧', 'fin:asset:depreciate', 'BUTTON', NULL
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 139 OR code = 'fin:asset:depreciate');

INSERT INTO sys_permission (id, parent_id, name, code, type, path)
SELECT 140, 137, '资产处置', 'fin:asset:dispose', 'BUTTON', NULL
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 140 OR code = 'fin:asset:dispose');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.code IN ('fin:asset', 'fin:asset:write', 'fin:asset:depreciate', 'fin:asset:dispose')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
