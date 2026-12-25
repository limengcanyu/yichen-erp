-- ============================================
-- M83 往来对账单（V79）
--
-- 口径见 docs/arap-statement-design.md：
--   · 只补「金额冲减」一类流水（D1）：发生与核销都能从既有表精确重建，
--     唯独 reduceReceivable / reducePayable 是原地把 amount 改小、不留结构化痕迹
--   · 历史冲减不回填（D2）：只能解析 remark 文本，猜错比不猜更坏
--   · 只读页：只给一个菜单权限，无 create / action（D13）
--
-- 规矩（踩坑清单）：
--   ① 继承 BaseEntity 的表必须有 doc_no / status / remark 列（坑 15）；
--      本表是流水，doc_no / status 恒 NULL，只为列对齐，不设单号
--   ② 权限 id 一律动态取号，不写死（坑 48）；一行一条 INSERT（坑 56）
--   ③ 唯一索引全部带 WHERE deleted = FALSE（坑 18）
-- ============================================

-- ---------------------------------------------------------------- 1) 冲减流水
CREATE TABLE IF NOT EXISTS fin_arap_adjust (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32),
    arap_type         VARCHAR(16)   NOT NULL,
    target_id         BIGINT        NOT NULL,
    target_biz_type   VARCHAR(40)   NOT NULL,
    target_biz_no     VARCHAR(32),
    partner_id        BIGINT        NOT NULL,
    amount            DECIMAL(18,4) NOT NULL,
    adjust_date       DATE          NOT NULL,
    biz_type          VARCHAR(40)   NOT NULL,
    biz_id            BIGINT,
    biz_no            VARCHAR(32),
    status            VARCHAR(16),
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE,
    remark            VARCHAR(500)
);

COMMENT ON TABLE fin_arap_adjust IS
    '往来金额冲减流水（M83）：只在退货冲原单时追加，是「amount 无历史版本」的唯一补丁';
COMMENT ON COLUMN fin_arap_adjust.doc_no IS
    '恒 NULL：流水不设单号，仅为 BaseEntity 列对齐（坑 15）';
COMMENT ON COLUMN fin_arap_adjust.arap_type IS
    'RECEIVABLE / PAYABLE：与账龄表的 type 同枚举值，避免两套叫法';
COMMENT ON COLUMN fin_arap_adjust.target_id IS
    '被冲减的 fin_receivable.id / fin_payable.id：对账单靠它倒推「某日当时金额」';
COMMENT ON COLUMN fin_arap_adjust.target_biz_type IS
    '冗余：被冲减单据的业务类型（SALES_DELIVERY / PURCHASE_RECEIVE），免得多查一次原单';
COMMENT ON COLUMN fin_arap_adjust.target_biz_no IS
    '冗余：被冲减单据号（出库单 / 入库单），明细行展示用';
COMMENT ON COLUMN fin_arap_adjust.amount IS
    '正数 = 减少额（设计 D4：永不出现负数，方向由 arap_type 与借贷列表达）';
COMMENT ON COLUMN fin_arap_adjust.adjust_date IS
    '冲减发生日 = 退货单业务日期（不是首次写库时间）：对账单按它落期间，不能用 created_time';
COMMENT ON COLUMN fin_arap_adjust.biz_type IS
    '来源单据类型：SALES_RETURN / PURCHASE_RETURN，与 VoucherBizType 同码，明细行中文名走同一份字典';
COMMENT ON COLUMN fin_arap_adjust.biz_id IS
    '来源单据 id（退货单）';
COMMENT ON COLUMN fin_arap_adjust.biz_no IS
    '来源单据号（退货单号）';

ALTER TABLE fin_arap_adjust DROP CONSTRAINT IF EXISTS ck_fin_arap_adjust_amount;
ALTER TABLE fin_arap_adjust ADD CONSTRAINT ck_fin_arap_adjust_amount CHECK (amount > 0);

CREATE INDEX IF NOT EXISTS idx_fin_arap_adjust_target
    ON fin_arap_adjust (arap_type, target_id) WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_fin_arap_adjust_partner
    ON fin_arap_adjust (tenant_id, arap_type, partner_id, adjust_date);

-- 幂等：一张退货单对同一张原单只冲一次。
-- 含 target_id 而非只按 biz_id：一张退货单可能同时冲减多张原单（M43 按原单分组）。
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_arap_adjust_biz
    ON fin_arap_adjust (tenant_id, arap_type, biz_type, biz_id, target_id) WHERE deleted = FALSE;

-- ---------------------------------------------------------------- 2) 权限
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'fin:manage' AND deleted = FALSE LIMIT 1),
       '往来对账单', 'fin:arap-statement', 'MENU', '/finance/arap-statement', 67
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'fin:arap-statement');

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission)
           + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('fin:arap-statement')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
