-- 0.2.1 增量迁移：存量 MySQL 库启动时自动执行。
-- MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，重复执行会报 1060/1091/1061，
-- 由 DbSchema 识别这些错误码后跳过，因此本文件可反复执行。

ALTER TABLE `notifications` ADD COLUMN `occurrence` BIGINT NOT NULL DEFAULT 0;

ALTER TABLE `notifications` DROP INDEX `uq_notifications_user_event`;

CREATE UNIQUE INDEX `uq_notifications_user_event_occ` ON `notifications` (`user_id`, `event_id`, `occurrence`);

CREATE TABLE IF NOT EXISTS `alarm_event_episodes` (
  `tenant` VARCHAR(191) NOT NULL,
  `event_id` VARCHAR(191) NOT NULL,
  `episode_start` BIGINT NOT NULL,
  `last_seen` BIGINT NOT NULL,
  PRIMARY KEY (`tenant`, `event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
