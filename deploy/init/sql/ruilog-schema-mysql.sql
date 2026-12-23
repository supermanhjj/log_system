-- RuiLog 关系库 MySQL 5.7 / PolarDB MySQL 5.7 兼容 schema
-- 由 scripts/gen_mysql_schema.py 从 PostgreSQL information_schema 生成；
-- JSONB 在 MySQL 5.7 下用 VARCHAR/LONGTEXT 保存 JSON 字符串，避免 TEXT/JSON 不能带默认值。
SET NAMES utf8mb4;

CREATE TABLE IF NOT EXISTS `agent_commands` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT 'i6000',
  `hostname` VARCHAR(191) NOT NULL,
  `type` VARCHAR(1024) NOT NULL,
  `payload` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `status` VARCHAR(191) NOT NULL DEFAULT 'pending',
  `task_id` INT,
  `detail` TEXT,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `delivered_at` DATETIME(3),
  `acked_at` DATETIME(3),
  PRIMARY KEY (`id`),
  KEY `idx_agent_commands_tenant_status` (`tenant_id`, `hostname`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `agent_upgrade_tasks` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT 'i6000',
  `target_version` VARCHAR(1024) NOT NULL,
  `concurrency` INT NOT NULL DEFAULT 1,
  `created_by` VARCHAR(1024) DEFAULT 'system',
  `status` VARCHAR(1024) NOT NULL DEFAULT 'running',
  `note` TEXT,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` DATETIME(3),
  PRIMARY KEY (`id`),
  KEY `idx_agent_upgrade_tasks_tenant` (`tenant_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `agents` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT 'i6000',
  `hostname` VARCHAR(191) NOT NULL,
  `ip` TEXT,
  `observed_ip` TEXT,
  `version` TEXT,
  `region` TEXT,
  `os` TEXT,
  `status_override` TEXT,
  `heartbeat_timeout_sec` INT,
  `host_values` VARCHAR(1024) NOT NULL DEFAULT '[]',
  `source_keys` VARCHAR(1024) NOT NULL DEFAULT '[]',
  `field_map` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `config` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `tags` VARCHAR(1024) NOT NULL DEFAULT '[]',
  `extra` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `note` TEXT,
  `heartbeat_count` BIGINT NOT NULL DEFAULT 0,
  `first_seen` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `last_seen` DATETIME(3),
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_agents_tenant_hostname` (`tenant_id`, `hostname`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `ai_capabilities` (
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT 'i6000',
  `cap_key` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `description` VARCHAR(1024) NOT NULL DEFAULT '',
  `status` VARCHAR(1024) NOT NULL DEFAULT 'planned',
  `enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `config` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `note` VARCHAR(1024) NOT NULL DEFAULT '',
  `sort_order` INT NOT NULL DEFAULT 0,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY `uq_ai_capabilities_tenant_key` (`tenant_id`, `cap_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `ai_grammar_rules` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT 'i6000',
  `category` VARCHAR(191) NOT NULL,
  `rule_key` VARCHAR(191) NOT NULL,
  `rule_value` VARCHAR(1024) NOT NULL DEFAULT '',
  `priority` INT NOT NULL DEFAULT 0,
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `note` VARCHAR(1024) NOT NULL DEFAULT '',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_ai_grammar_tenant_cat_key` (`tenant_id`, `category`, `rule_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `ai_model_providers` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL DEFAULT 'i6000',
  `name` VARCHAR(191) NOT NULL,
  `kind` VARCHAR(1024) NOT NULL,
  `provider` VARCHAR(1024) NOT NULL DEFAULT 'custom',
  `base_url` VARCHAR(1024) NOT NULL DEFAULT '',
  `model_name` VARCHAR(1024) NOT NULL DEFAULT '',
  `api_key` VARCHAR(1024) NOT NULL DEFAULT '',
  `cli_path` VARCHAR(1024) NOT NULL DEFAULT '',
  `cli_args` VARCHAR(1024) NOT NULL DEFAULT '',
  `work_dir` VARCHAR(1024) NOT NULL DEFAULT '',
  `timeout` INT NOT NULL DEFAULT 30,
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `is_default` TINYINT(1) NOT NULL DEFAULT 0,
  `note` VARCHAR(1024) NOT NULL DEFAULT '',
  `extra` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_ai_providers_tenant_name` (`tenant_id`, `name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `alarm_event_states` (
  `tenant` VARCHAR(191) NOT NULL DEFAULT 'default',
  `event_id` VARCHAR(191) NOT NULL,
  `status` VARCHAR(1024) NOT NULL DEFAULT '告警中',
  `handler` TEXT,
  `reason` TEXT,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`tenant`, `event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `alarm_notify_state` (
  `tenant` VARCHAR(191) NOT NULL,
  `event_id` VARCHAR(191) NOT NULL,
  `last_notified_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`tenant`, `event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `alarm_rule_templates` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `name` VARCHAR(191) NOT NULL,
  `category` VARCHAR(1024) NOT NULL DEFAULT '通用',
  `description` VARCHAR(1024) NOT NULL DEFAULT '',
  `match_source` TEXT,
  `match_log_class` TEXT,
  `match_source_type` TEXT,
  `match_level` TEXT,
  `match_status_gte` INT,
  `keyword` TEXT,
  `window_minutes` INT NOT NULL DEFAULT 5,
  `threshold` INT NOT NULL DEFAULT 1,
  `level` VARCHAR(1024) NOT NULL DEFAULT '警告',
  `notify` VARCHAR(1024) NOT NULL DEFAULT '',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `owner` VARCHAR(1024) NOT NULL DEFAULT 'system',
  `sort_order` INT NOT NULL DEFAULT 0,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_alarm_rule_templates_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `alarm_rules` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant` VARCHAR(191) NOT NULL DEFAULT 'default',
  `name` VARCHAR(1024) NOT NULL,
  `match_source` TEXT,
  `match_log_class` TEXT,
  `match_source_type` TEXT,
  `match_level` TEXT,
  `match_status_gte` INT,
  `keyword` TEXT,
  `window_minutes` INT NOT NULL DEFAULT 5,
  `threshold` INT NOT NULL DEFAULT 1,
  `level` VARCHAR(1024) NOT NULL DEFAULT '警告',
  `notify` VARCHAR(1024) NOT NULL DEFAULT '',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `owner` VARCHAR(1024) NOT NULL DEFAULT 'system',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_alarm_rules_tenant` (`tenant`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `audit_log` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `tenant_id` INT,
  `user_id` INT,
  `user_name` VARCHAR(1024) NOT NULL DEFAULT '',
  `account` VARCHAR(1024) NOT NULL DEFAULT '',
  `action` VARCHAR(1024) NOT NULL,
  `target` VARCHAR(1024) NOT NULL DEFAULT '',
  `detail` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `ip` VARCHAR(1024) NOT NULL DEFAULT '',
  `result` VARCHAR(1024) NOT NULL DEFAULT 'success',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_audit_created` (`created_at`)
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

CREATE TABLE IF NOT EXISTS `dashboards` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant` VARCHAR(191) NOT NULL DEFAULT 'default',
  `name` VARCHAR(1024) NOT NULL,
  `owner` VARCHAR(1024) NOT NULL DEFAULT '系统',
  `description` VARCHAR(1024) NOT NULL DEFAULT '',
  `status` VARCHAR(1024) NOT NULL DEFAULT 'running',
  `default_range` VARCHAR(1024) NOT NULL DEFAULT '近 24 小时',
  `widgets` VARCHAR(4096) NOT NULL DEFAULT '[]',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_dashboards_tenant` (`tenant`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `data_sources` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant` VARCHAR(191) NOT NULL DEFAULT 'default',
  `source_key` VARCHAR(191) NOT NULL,
  `display_name` TEXT,
  `ingest_type` VARCHAR(1024) NOT NULL DEFAULT 'Agent',
  `endpoint` TEXT,
  `region` TEXT,
  `encoding` VARCHAR(1024) DEFAULT 'UTF-8',
  `parser_rule` TEXT,
  `sample_rate` INT DEFAULT 100,
  `target_index` TEXT,
  `field_map` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `tags` VARCHAR(1024) NOT NULL DEFAULT '[]',
  `extra` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `status_override` TEXT,
  `silence_warn_min` INT,
  `silence_offline_min` INT,
  `owner` VARCHAR(1024) DEFAULT 'system',
  `note` TEXT,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `data_sources_tenant_source_key_key` (`tenant`, `source_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 平台组件自监测事件（告警中心与自监测总览共用）。
-- event_id 形如 <component> 或 source:<tenant>:<source_key>；数据源静默恢复后置「已恢复」。
CREATE TABLE IF NOT EXISTS `platform_health_events` (
  `event_id` VARCHAR(128) NOT NULL,
  `name` TEXT NOT NULL,
  `level` VARCHAR(16) NOT NULL,
  `source` VARCHAR(128) NOT NULL,
  `component` VARCHAR(64) NOT NULL,
  `group_name` VARCHAR(32) NOT NULL DEFAULT '',
  `health_status` VARCHAR(16) NOT NULL,
  `detail` TEXT,
  `status` VARCHAR(16) NOT NULL,
  `first_seen` DATETIME(3) NOT NULL,
  `last_seen` DATETIME(3) NOT NULL,
  `recovered_at` DATETIME(3) NULL,
  `updated_at` DATETIME(3) NOT NULL,
  PRIMARY KEY (`event_id`),
  KEY `idx_platform_health_status` (`status`),
  KEY `idx_platform_health_source` (`source`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `hosts` (
  `host` VARCHAR(191) NOT NULL,
  `tenant` VARCHAR(1024) NOT NULL,
  `env` VARCHAR(1024) NOT NULL DEFAULT 'prod',
  `role` TEXT,
  `note` TEXT,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`host`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `ingest_security_audit` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `ts` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `collector_code` VARCHAR(1024) NOT NULL DEFAULT '',
  `action` VARCHAR(1024) NOT NULL,
  `injected` VARCHAR(1024) NOT NULL DEFAULT '',
  `inferred` VARCHAR(1024) NOT NULL DEFAULT '',
  `final_tenant` VARCHAR(1024) NOT NULL DEFAULT '',
  `host` VARCHAR(1024) NOT NULL DEFAULT '',
  `src_file` VARCHAR(1024) NOT NULL DEFAULT '',
  `sample` VARCHAR(1024) NOT NULL DEFAULT '',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `ingest_settings` (
  `key` VARCHAR(191) NOT NULL,
  `value` LONGTEXT NOT NULL,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `log_collectors` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `code` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL DEFAULT '',
  `tenant_allow` VARCHAR(1024) NOT NULL DEFAULT '[]',
  `key_hash` VARCHAR(1024) NOT NULL DEFAULT '',
  `last_seen` DATETIME(3),
  `retire_at` DATETIME(3) DEFAULT NULL,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `log_collectors_code_key` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `log_parsers` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `code` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `ptype` VARCHAR(1024) NOT NULL,
  `definition` LONGTEXT NOT NULL,
  `description` VARCHAR(1024) NOT NULL DEFAULT '',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `log_parsers_code_key` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `namespace_tenant` (
  `namespace` VARCHAR(191) NOT NULL,
  `tenant` VARCHAR(1024) NOT NULL,
  `note` VARCHAR(1024) NOT NULL DEFAULT '',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`namespace`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `notifications` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant` VARCHAR(191) NOT NULL,
  `user_id` BIGINT NOT NULL,
  `event_id` VARCHAR(191) NOT NULL,
  `rule_name` VARCHAR(255) NOT NULL DEFAULT '',
  `level` VARCHAR(32) NOT NULL DEFAULT '警告',
  `title` VARCHAR(255) NOT NULL DEFAULT '',
  `body` VARCHAR(1024) NOT NULL DEFAULT '',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `read_at` DATETIME(3),
  `occurrence` BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_notifications_user_event_occ` (`user_id`, `event_id`, `occurrence`),
  KEY `idx_notifications_user_read` (`user_id`, `read_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `alarm_event_episodes` (
  `tenant` VARCHAR(191) NOT NULL,
  `event_id` VARCHAR(191) NOT NULL,
  `episode_start` BIGINT NOT NULL,
  `last_seen` BIGINT NOT NULL,
  PRIMARY KEY (`tenant`, `event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `roles` (
  `key` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `scope_desc` VARCHAR(1024) NOT NULL DEFAULT '',
  `is_builtin` TINYINT(1) NOT NULL DEFAULT 1,
  `sort_order` INT NOT NULL DEFAULT 0,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `saved_views` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` VARCHAR(191) NOT NULL,
  `owner` VARCHAR(191) NOT NULL,
  `name` VARCHAR(191) NOT NULL,
  `payload` VARCHAR(4096) NOT NULL DEFAULT '{}',
  `created_at` DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `saved_views_tenant_id_owner_name_key` (`tenant_id`, `owner`, `name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `log_export_tasks` (
  `task_id` VARCHAR(64) NOT NULL,
  `tenant_id` VARCHAR(191) NOT NULL,
  `owner` VARCHAR(191) NOT NULL,
  `status` VARCHAR(32) NOT NULL,
  `request_payload` LONGTEXT NOT NULL,
  `total` BIGINT NOT NULL DEFAULT -1,
  `processed` BIGINT NOT NULL DEFAULT 0,
  `file_name` VARCHAR(255) NOT NULL DEFAULT '',
  `file_path` VARCHAR(1024) NOT NULL DEFAULT '',
  `file_size` BIGINT NOT NULL DEFAULT 0,
  `error_message` VARCHAR(1024) NOT NULL DEFAULT '',
  `note` VARCHAR(512) NOT NULL DEFAULT '',
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` DATETIME(3),
  `expires_at` DATETIME(3),
  PRIMARY KEY (`task_id`),
  KEY `idx_log_export_tasks_owner` (`owner`, `created_at`),
  KEY `idx_log_export_tasks_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `storage_config` (
  `id` SMALLINT NOT NULL DEFAULT 1,
  `retain_days` INT NOT NULL DEFAULT 30,
  `roll_threshold` INT NOT NULL DEFAULT 80,
  `hot_cold_strategy` VARCHAR(1024) NOT NULL DEFAULT 'hot7d',
  `quota_gb` INT NOT NULL DEFAULT 0,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `aggregate_retain_days` INT NOT NULL DEFAULT 90,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `storage_snapshots` (
  `snap_date` DATE NOT NULL,
  `scope` VARCHAR(191) NOT NULL DEFAULT 'all',
  `used_bytes` BIGINT NOT NULL DEFAULT 0,
  `doc_count` BIGINT NOT NULL DEFAULT 0,
  `index_count` INT NOT NULL DEFAULT 0,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`snap_date`, `scope`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `system_params` (
  `pkey` VARCHAR(191) NOT NULL,
  `pvalue` VARCHAR(1024) NOT NULL DEFAULT '',
  `ptype` VARCHAR(1024) NOT NULL DEFAULT 'string',
  `label` VARCHAR(1024) NOT NULL DEFAULT '',
  `note` VARCHAR(1024) NOT NULL DEFAULT '',
  `options` VARCHAR(1024) NOT NULL DEFAULT '[]',
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`pkey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `tenants` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `code` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `tenants_code_key` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `log_pipelines` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `code` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `priority` INT NOT NULL DEFAULT 100,
  `match` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `parser_id` INT,
  `mapping` VARCHAR(1024) NOT NULL DEFAULT '{}',
  `tenant_code` VARCHAR(1024) NOT NULL DEFAULT '',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `log_pipelines_code_key` (`code`),
  CONSTRAINT `log_pipelines_parser_id_fkey` FOREIGN KEY (`parser_id`) REFERENCES `log_parsers`(`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `permissions` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `role_key` VARCHAR(191) NOT NULL,
  `resource` VARCHAR(191) NOT NULL,
  `action` VARCHAR(191) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `permissions_role_key_resource_action_key` (`role_key`, `resource`, `action`),
  CONSTRAINT `permissions_role_key_fkey` FOREIGN KEY (`role_key`) REFERENCES `roles`(`key`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `tenant_quotas` (
  `tenant_code` VARCHAR(191) NOT NULL,
  `quota_gb` INT NOT NULL DEFAULT 0,
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`tenant_code`),
  CONSTRAINT `tenant_quotas_tenant_code_fkey` FOREIGN KEY (`tenant_code`) REFERENCES `tenants`(`code`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `users` (
  `id` INT NOT NULL AUTO_INCREMENT,
  `tenant_id` INT NOT NULL,
  `account` VARCHAR(191) NOT NULL,
  `name` VARCHAR(1024) NOT NULL,
  `password_hash` VARCHAR(1024) NOT NULL,
  `role_key` VARCHAR(191) NOT NULL,
  `phone` VARCHAR(1024) NOT NULL DEFAULT '',
  `email` VARCHAR(1024) NOT NULL DEFAULT '',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `last_login_at` DATETIME(3),
  `last_login_ip` VARCHAR(1024) NOT NULL DEFAULT '',
  `is_builtin` TINYINT(1) NOT NULL DEFAULT 0,
  `token_version` BIGINT NOT NULL DEFAULT 0,
  `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_users_tenant` (`tenant_id`),
  UNIQUE KEY `users_account_key` (`account`),
  CONSTRAINT `users_role_key_fkey` FOREIGN KEY (`role_key`) REFERENCES `roles`(`key`) ON DELETE NO ACTION,
  CONSTRAINT `users_tenant_id_fkey` FOREIGN KEY (`tenant_id`) REFERENCES `tenants`(`id`) ON DELETE NO ACTION
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
