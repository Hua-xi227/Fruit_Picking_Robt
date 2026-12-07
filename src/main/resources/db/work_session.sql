-- ===================================================================
--  work_session —— 采摘作业记录表
--  一次完整作业 = 一条记录（老师任务书第 4/5/6/7 条的落点）
--
--  数据来源：设备 GUI 上报的 gui_state.telemetry（通过 POST /api/gui/{id}/state
--            或 WebSocket gui_state 消息），由 WorkSessionService 自动落库。
--  设备端无需任何改动。
--
--  统计维度：
--    scan_rounds    视觉扫描遍数          （第4条：使用表格展示视觉扫描次数）
--    detected_count 识别果实总数          （第5条：使用表格展示识别果实数量）
--    picked_count   累计采摘次数          （第6条：机械臂完整流程动态累计）
--    phase/started_at/ended_at            （第7条：与作业次数统计正确关联）
-- ===================================================================

CREATE TABLE IF NOT EXISTS work_session (
    id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    device_id       VARCHAR(64)     NOT NULL                COMMENT '设备ID，如 CAR-01',
    source          VARCHAR(32)     NOT NULL DEFAULT 'real_robot'
                    COMMENT '数据来源：real_robot=真车作业 / simulation=模拟器或轨迹回放（不计入作业次数统计）',
    site            VARCHAR(64)     NULL                    COMMENT '场地，如 雄安 / 白云农场',
    started_at      DATETIME(3)     NOT NULL                COMMENT '作业开始时间',
    ended_at        DATETIME(3)     NULL                    COMMENT '作业结束时间（未结束为 NULL）',
    phase           VARCHAR(16)     NOT NULL DEFAULT 'RUNNING'
                    COMMENT '作业状态：RUNNING / COMPLETED / STOPPED / ABNORMAL',
    scan_rounds     INT             NOT NULL DEFAULT 0      COMMENT '视觉扫描遍数',
    detected_count  INT             NOT NULL DEFAULT 0      COMMENT '识别到的果实总数',
    picked_count    INT             NOT NULL DEFAULT 0      COMMENT '累计采摘次数（机械臂完整循环数）',
    current_scan    INT             NOT NULL DEFAULT 0      COMMENT '当前扫描点序号',
    total_scans     INT             NOT NULL DEFAULT 0      COMMENT '总扫描点数',
    created_at      TIMESTAMP(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      TIMESTAMP(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
                    ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    INDEX idx_ws_device_time (device_id, started_at),
    INDEX idx_ws_device_phase (device_id, phase)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 历史作业明细（作业统计页面用）
CREATE TABLE IF NOT EXISTS work_session_event (
    id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    session_id      BIGINT UNSIGNED NOT NULL                COMMENT '关联 work_session.id',
    device_id       VARCHAR(64)     NOT NULL,
    event_type      VARCHAR(32)     NOT NULL                COMMENT 'SCAN_START / DETECTED / PICKED / FINISHED',
    event_at        DATETIME(3)     NOT NULL,
    scan_index      INT             NULL                    COMMENT '触发时的扫描点序号',
    value           INT             NOT NULL DEFAULT 0      COMMENT '事件数值（识别数 / 采摘数）',
    detail_json     JSON            NULL                    COMMENT '附加信息',
    PRIMARY KEY (id),
    INDEX idx_wse_session_time (session_id, event_at),
    INDEX idx_wse_device_time (device_id, event_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
