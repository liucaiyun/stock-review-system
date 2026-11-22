-- @signal_snapshot 加 capture_date / lag_days 之前的记录：
-- 那些行是「用磁盘旧缓存算出来的判断」，但当时没记判断日期，
-- 事后无法区分「当天算的」和「读了三天前 K 线算的」。
-- 回填规则：把 capture_date 置为 trade_date 之后的第一个自然日（一定 > trade_date），
-- 让 outcomeStats 里的前视偏差过滤器自动把它们排除掉，而不是删数据——
-- 留着仍可用于「那天大盘是什么样」的追溯，只是不参与命中率统计。

ALTER TABLE signal_snapshot ADD COLUMN IF NOT EXISTS capture_date DATE;
ALTER TABLE signal_snapshot ADD COLUMN IF NOT EXISTS lag_days INT;

UPDATE signal_snapshot
SET capture_date = DATEADD('DAY', 1, trade_date)
WHERE capture_date IS NULL;

UPDATE signal_snapshot
SET lag_days = 1
WHERE lag_days IS NULL;
