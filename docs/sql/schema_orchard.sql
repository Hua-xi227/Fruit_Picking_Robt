-- =====================================================================
-- 果园作业路线（v2）—— 按《机器人云端同步字段说明》第 7 节 route 规范重做
--
-- 规范要点：
--   1) 坐标是「路线局部平面系」：x 向东、y 向北，单位 m
--   2) origin_lat / origin_lon 为 WGS84 原点
--   3) lanes[] 为按执行顺序排列的作业访问段
--   4) path[] 为展开后的完整执行轨迹点；recorded_path 为物理采集路径（可空）
--   5) 经纬度由局部坐标反算（规范给定公式）：
--        lat = origin_lat + degrees(y / 6378137)
--        lng = origin_lon + degrees(x / (6378137 * cos(radians(origin_lat))))
--
-- 存储策略（规范第 11 节建议）：
--   完整 route 原样存 JSON（允许额外键），同时把 lanes 展开成行表便于查询
--   并把反算出的经纬度一并存下（地图/旧接口可直接用）
--
-- ⚠️ 本脚本会重建两张表（原 orchard_tasks / orchard_task_rows 只有测试数据）
--    执行：
--      docker exec -i fruitpicking-mysql mysql -uroot -p1234 \
--        --default-character-set=utf8mb4 fruitpicking < /data/schema_orchard_v2.sql
-- =====================================================================

SET NAMES utf8mb4;

DROP TABLE IF EXISTS `orchard_task_rows`;
DROP TABLE IF EXISTS `orchard_tasks`;

-- ---------------------------------------------------------------------
-- 1. 作业路线主表
-- ---------------------------------------------------------------------
CREATE TABLE `orchard_tasks` (
  `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `name`              VARCHAR(128)    NOT NULL COMMENT '任务/路线名称',
  `device_id`         VARCHAR(64)     NOT NULL DEFAULT 'CAR-01' COMMENT '采集/执行设备',
  `status`            VARCHAR(16)     NOT NULL DEFAULT 'ready'
                      COMMENT 'draft=示教中 / ready=可作业 / running=作业中 / done=已完成',
  `note`              VARCHAR(255)    NULL,

  -- 规范 route 的标量字段
  `origin_lat`        DECIMAL(10,7)   NOT NULL COMMENT 'route.origin_lat，局部坐标原点纬度',
  `origin_lon`        DECIMAL(10,7)   NOT NULL COMMENT 'route.origin_lon，局部坐标原点经度',
  `interval_m`        DECIMAL(8,3)    NULL COMMENT 'route.interval_m 采摘间距 m',
  `start_offset_m`    DECIMAL(8,3)    NULL COMMENT 'route.start_offset_m 起点偏移 m',
  `end_margin_m`      DECIMAL(8,3)    NULL COMMENT 'route.end_margin_m 终点采摘余量 m',
  `single_side_harvest` TINYINT(1)    NULL COMMENT 'route.single_side_harvest 双遍开关',
  `double_pass`       TINYINT(1)      NULL COMMENT 'route.double_pass 与 single_side_harvest 一致',
  `pass_count`        INT             NULL COMMENT 'route.pass_count 1 单遍 / 2 双遍',
  `road_count`        INT             NULL COMMENT 'route.road_count 物理道路数',
  `preview_only`      TINYINT(1)      NOT NULL DEFAULT 0 COMMENT 'route.preview_only 离线预览标记',

  -- 统计与完整 JSON
  `lane_count`        INT             NOT NULL DEFAULT 0 COMMENT 'lanes 数量',
  `path_point_count`  INT             NOT NULL DEFAULT 0 COMMENT 'path 点数',
  `total_distance_m`  DECIMAL(10,2)   NULL COMMENT '沿途累计长度 m（path 优先，缺省按 lanes 估算）',
  `route_json`        JSON            NOT NULL COMMENT '完整 route 对象（原样保留，允许额外键）',

  `created_at`        DATETIME(3)     NOT NULL,
  `updated_at`        DATETIME(3)     NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_orchard_tasks_device` (`device_id`),
  KEY `idx_orchard_tasks_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='果园作业路线（规范 route 结构）';

-- ---------------------------------------------------------------------
-- 2. 作业访问段（lanes 展开）—— 字段与规范 lanes[] 一一对应
-- ---------------------------------------------------------------------
CREATE TABLE `orchard_task_rows` (
  `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `task_id`         BIGINT UNSIGNED NOT NULL,
  `lane_index`      INT             NOT NULL COMMENT '在 lanes 数组中的下标（0 起）',

  `lane_id`         INT             NOT NULL COMMENT 'lanes[].id 访问段编号（1 起）',
  `visit_index`     INT             NULL COMMENT 'lanes[].visit_index 执行序号（1 起）',
  `road_id`         INT             NULL COMMENT 'lanes[].road_id 物理道路编号',
  `pass_number`     INT             NULL COMMENT 'lanes[].pass_number 遍数',
  `drive_direction` INT             NULL COMMENT 'lanes[].drive_direction 1 前进 / -1 倒车',

  -- 局部平面坐标（规范：x 东、y 北，m）
  `start_x`         DECIMAL(12,3)   NOT NULL,
  `start_y`         DECIMAL(12,3)   NOT NULL,
  `end_x`           DECIMAL(12,3)   NOT NULL,
  `end_y`           DECIMAL(12,3)   NOT NULL,
  `rec_start_x`     DECIMAL(12,3)   NULL COMMENT 'lanes[].recorded_start[0]',
  `rec_start_y`     DECIMAL(12,3)   NULL COMMENT 'lanes[].recorded_start[1]',
  `rec_end_x`       DECIMAL(12,3)   NULL COMMENT 'lanes[].recorded_end[0]',
  `rec_end_y`       DECIMAL(12,3)   NULL COMMENT 'lanes[].recorded_end[1]',

  `start_index`     INT             NULL COMMENT 'lanes[].start_index 入口在 path 中的索引',
  `end_index`       INT             NULL COMMENT 'lanes[].end_index 出口在 path 中的索引（含）',
  `stop_distances`  JSON            NULL COMMENT 'lanes[].stop_distances 计划停车距离数组',
  `harvest_start_x` DECIMAL(12,3)   NULL,
  `harvest_start_y` DECIMAL(12,3)   NULL,
  `harvest_end_x`   DECIMAL(12,3)   NULL,
  `harvest_end_y`   DECIMAL(12,3)   NULL,

  -- 由局部坐标按规范公式反算的经纬度（便于地图直接使用）
  `start_lat`       DECIMAL(10,7)   NOT NULL,
  `start_lng`       DECIMAL(10,7)   NOT NULL,
  `end_lat`         DECIMAL(10,7)   NOT NULL,
  `end_lng`         DECIMAL(10,7)   NOT NULL,
  `length_m`        DECIMAL(10,2)   NULL COMMENT '该段直线长度 m',

  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_orchard_lane` (`task_id`, `lane_index`),
  CONSTRAINT `fk_orchard_rows_task` FOREIGN KEY (`task_id`)
    REFERENCES `orchard_tasks` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
  COMMENT='果园作业访问段（规范 lanes[]）';

SELECT 'orchard_tasks' AS table_name, COUNT(*) AS rows_now FROM orchard_tasks
UNION ALL
SELECT 'orchard_task_rows', COUNT(*) FROM orchard_task_rows;
