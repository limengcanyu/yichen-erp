-- M69 检验结论判定联动冻结（docs/serial-inspection-design.md）
-- 目的：把 base_serial.inspection_status 从「从来没人写过」的字段接成真正的判定入口。
-- 结论不合格（FAILED）时由 SerialService#judgeInspection 在同一行上写 FROZEN，
-- 出库/盘亏沿用 M68 的 30006 守卫，不需要第二套冻结实现。

ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS inspection_note VARCHAR(200);
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS inspection_at TIMESTAMP;

COMMENT ON COLUMN base_serial.inspection_status IS '检验结论：NONE未检 / PENDING待检 / PASSED合格 / FAILED不合格（FAILED 会自动冻结）';
COMMENT ON COLUMN base_serial.inspection_note IS '检验结论说明（FAILED 必填，会拼进冻结原因：「检验不合格：<说明>」）';
COMMENT ON COLUMN base_serial.inspection_at IS '检验结论最后判定时间';
