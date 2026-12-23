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

CREATE TABLE IF NOT EXISTS `collector_configs` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT '',
  `namespace` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `cluster_id` VARCHAR(1024) NOT NULL DEFAULT 'default',
  `image_repo` VARCHAR(1024) NOT NULL DEFAULT 'ruilog-fluent-bit',
  `image_version` VARCHAR(1024) NOT NULL DEFAULT '0.2.2',
  `image_arch` VARCHAR(1024) NOT NULL DEFAULT 'amd64',
  `credential_code` VARCHAR(1024) NOT NULL DEFAULT '',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_collector_configs_tenant_ns` (`tenant_id`, `namespace`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `collector_apps` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `collector_id` INT NOT NULL,
  `container_name` VARCHAR(191) NOT NULL,
  `app_name` VARCHAR(1024) NOT NULL,
  `multiline` VARCHAR(1024) NOT NULL DEFAULT 'ruilog-managed',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_collector_apps_container` (`collector_id`, `container_name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 采集器凭证重签过渡期：NULL 表示正常有效，到期后失效
ALTER TABLE `log_collectors` ADD COLUMN `retire_at` DATETIME(3) DEFAULT NULL;

-- JWT 版本号：登出/改密/重置密码/停用时递增，使旧 Token 失效
ALTER TABLE `users` ADD COLUMN `token_version` BIGINT NOT NULL DEFAULT 0;
