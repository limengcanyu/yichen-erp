-- M124：委外发料单补「对方单号」。
--
-- 动机：MES 发料（MR 前缀）→ ERP 委外发料单（SCL 前缀）是 N:1 的多张单，
-- 而 pur_subcontract_issue 从不记 MES 单号，导致「按单号回填成本」「按单号对账」
-- 只能靠「委外单 + 物料 + 数量 + 日期」猜——同一个委外单名下已有 4 张 MES 单时必然错配。
--
-- 与 M118 的 pur_subcontract.external_no 同构：跨系统单据都留一个对方单号。
ALTER TABLE pur_subcontract_issue ADD COLUMN IF NOT EXISTS external_no VARCHAR(64);

-- 部分唯一索引：同一张 MES 领料单只该落一张 ERP 发料单（同单重推靠幂等键挡，
-- 换幂等键重推则由本索引在库层兜住）。external_no 为空的老数据不参与唯一性。
CREATE UNIQUE INDEX IF NOT EXISTS uk_pur_subcontract_issue_external_no
    ON pur_subcontract_issue (tenant_id, external_no)
    WHERE deleted = FALSE AND external_no IS NOT NULL;

COMMENT ON COLUMN pur_subcontract_issue.external_no IS '对方系统单号（M124）：MES 领料单号，用于成本回填与跨系统对账';
