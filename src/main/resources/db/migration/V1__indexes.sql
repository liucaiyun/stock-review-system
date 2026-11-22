-- 索引迁移：ddl-auto=update 不会给老库补索引，这里显式建，可重复执行。
-- （唯一索引 uq_watch_code 在 FlywayMigrationRunner 里单独处理，因为老库可能有重复代码需先清理。）
CREATE INDEX IF NOT EXISTS idx_trade_code_date ON trade_record (code, trade_date);
CREATE INDEX IF NOT EXISTS idx_trade_date ON trade_record (trade_date);
CREATE INDEX IF NOT EXISTS idx_discipline_code_status ON discipline_event (code, status);
CREATE INDEX IF NOT EXISTS idx_trade_plan_code_status ON trade_plan (code, status);
