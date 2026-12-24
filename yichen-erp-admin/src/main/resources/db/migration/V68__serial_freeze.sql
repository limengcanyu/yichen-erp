-- M68 序列号冻结生效（docs/serial-freeze-design.md）
-- 「冻结」不只是档案上的标签：出库公共闸（assertSerialOutbound）与账实修正（doAdjustQty）两处
-- 都会拒绝 FROZEN 的件。这里补「为什么冻结 / 什么时候变的」两列，只保留最近一次
-- （完整状态变更历史留给操作日志，不另建历史表——设计 D7）。
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS status_reason VARCHAR(200);
ALTER TABLE base_serial ADD COLUMN IF NOT EXISTS status_changed_at TIMESTAMP;

COMMENT ON COLUMN base_serial.status_reason IS '当前状态的说明：冻结原因 / 解冻原因（只保留最近一次，历史见操作日志）';
COMMENT ON COLUMN base_serial.status_changed_at IS '状态最后一次变化时间；改的人由 updated_by 承担';
