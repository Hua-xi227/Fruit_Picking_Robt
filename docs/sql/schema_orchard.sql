-- =====================================================================
-- 果园作业路线规划（示教 / 自动作业）
--
-- 设计：
--   orchard_tasks      作业任务主表（一条路线 = 一行）
--   orchard_task_rows  作业行明细（每行一组起终点经纬度）
--
-- 流程：
--   示教模式：小车实地走一遍 → 每行记录起点/终点经纬度 → POST /api/orchard/tasks 保存
--   作业模式：GET /api/orchard/tasks/{id} 加载 → 小车按行自动走 → 前端画路线+实时位置
--
-- 幂等：IF NOT EXISTS，可重复执行
-- 执行：
--   docker exec -i fruitpicking-mysql mysql -uroot -p1234 --default-character-set=utf8mb4 \
--     fruitpicking < /data/schema_orchard.sql
-- =====================================================================

SET NAMES utf8mb4;

-- ---------------------------------------------------------------------
-- 1. 作业任务主表
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `orchard_tasks` (
  `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `name`              VARCHAR(128)    NOT NULL COMMENT '任务名称（如：果园A区-第1路线）',
  `device_id`         VARCHAR(64)     NOT NULL DEFAULT 'CAR-01' COMMENT '执行设备',
  `status`            VARCHAR(16)     NOT NULL DEFAULT 'draft'
                      COMMENT 'draft=示教草稿 / ready=可作业 / running=作业中 / done=已完成',
  `row_count`         INT             NOT NULL DEFAULT 0 COMMENT '作业行数（示教记录了几行）',
  `total_distance_m`  DECIMAL(10,2)   NULL COMMENT '路线总长度（米，按经纬度估算）',
  `note`              VARCHAR(255)    NULL,
  `created_at`        DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`        DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_orchard_tasks_device` (`device_id`),
  KEY `idx_orchard_tasks_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='果园作业路线任务（示教保存 → 作业加载）';

-- ---------------------------------------------------------------------
-- 2. 作业行明细（每行头尾各一个点）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `orchard_task_rows` (
  `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `task_id`     BIGINT UNSIGNED NOT NULL COMMENT '所属任务',
  `row_index`   INT             NOT NULL COMMENT '行号（0 起，按作业顺序）',
  `start_lat`   DECIMAL(10,7)   NOT NULL COMMENT '行起点纬度',
  `start_lng`   DECIMAL(10,7)   NOT NULL COMMENT '行起点经度',
  `end_lat`     DECIMAL(10,7)   NOT NULL COMMENT '行终点纬度',
  `end_lng`     DECIMAL(10,7)   NOT NULL COMMENT '行终点经度',
  `heading`     DECIMAL(6,2)    NULL COMMENT '行方向（度，可选）',
  `note`        VARCHAR(128)    NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_orchard_row` (`task_id`, `row_index`),
  CONSTRAINT `fk_orchard_rows_task` FOREIGN KEY (`task_id`)
    REFERENCES `orchard_tasks` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='果园作业行明细（每行起终点经纬度）';

SELECT 'orchard_tasks' AS table_name, COUNT(*) AS rows_now FROM orchard_tasks
UNION ALL
SELECT 'orchard_task_rows', COUNT(*) FROM orchard_task_rows;
