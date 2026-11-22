-- @Version 乐观锁列：Hibernate(ddl-auto=update) 新增的是可空列，老行版本为 NULL，
-- 首次更新会因版本为空出错。这里把老行回填为 0（新库上无行可回填，等价空操作）。
UPDATE trade_record SET version = 0 WHERE version IS NULL;
UPDATE watch_stock SET version = 0 WHERE version IS NULL;
UPDATE discipline_event SET version = 0 WHERE version IS NULL;
UPDATE trade_plan SET version = 0 WHERE version IS NULL;
UPDATE equity_snapshot SET version = 0 WHERE version IS NULL;
UPDATE daily_review SET version = 0 WHERE version IS NULL;
UPDATE review_item SET version = 0 WHERE version IS NULL;
