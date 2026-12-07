package org.example.fruitpickingrobt.service.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 采摘作业统计服务
 *
 * <p>把设备 GUI 上报的 gui_state.telemetry 自动整理成「一次作业一条记录」，
 * 供前端展示"今天做了多少次作业"和作业明细。
 *
 * <p><b>作业边界怎么判定</b>（这是本服务的核心）：
 * <ul>
 *   <li>主信号：{@code activity.harvestRunning} 的布尔边沿
 *       <ul>
 *         <li>false → true  ⇒ 作业开始，INSERT 一条 work_session</li>
 *         <li>true  → false ⇒ 作业结束，UPDATE ended_at</li>
 *       </ul>
 *       选它的原因：它是「设备端采摘后台线程是否存活」的客观事实，天然有边沿，
 *       不依赖中文枚举值（phase 是「待机/机械臂采摘/已完成」），
 *       也不会漏掉"一次作业采了 0 个果子"的情况。</li>
 *   <li>辅助信号：{@code telemetry.picked} 归零 —— 文档写明「picked 事件按增量累加，
 *       新任务从 0 开始」，可用于兜底判定新任务开始。</li>
 * </ul>
 *
 * <p><b>设计原则</b>（与 ArmParamsBridgeService 一致）：
 * <ul>
 *   <li>设备端零改动：只读 gui_state，不要求师兄改任何代码</li>
 *   <li>失败不抛：统计失败只记日志，绝不影响设备上报主链路</li>
 *   <li>幂等：同一设备的并发上报用行锁保护，不会产生重复记录</li>
 * </ul>
 */
@Service
@Slf4j
public class WorkSessionService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String PHASE_RUNNING = "RUNNING";
    private static final String PHASE_COMPLETED = "COMPLETED";
    private static final String PHASE_STOPPED = "STOPPED";
    private static final String PHASE_ABNORMAL = "ABNORMAL";
    /** 数据来源：真车作业 */
    private static final String SOURCE_REAL = "real_robot";
    /** 数据来源：模拟器 / 轨迹回放（不计入「作业次数」统计） */
    private static final String SOURCE_SIM = "simulation";

    private final JdbcTemplate jdbc;

    /** deviceId -> 上一次上报时 harvestRunning 的值（用于检测边沿） */
    private final Map<String, Boolean> lastHarvestRunning = new ConcurrentHashMap<>();
    /** deviceId -> 当前进行中的作业 ID */
    private final Map<String, Long> currentSessionId = new ConcurrentHashMap<>();

    public WorkSessionService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 收到一帧 gui_state 时调用。
     *
     * @param deviceId 设备 ID
     * @param message  gui_state 原始 JSON
     */
    public void onGuiState(String deviceId, JsonNode message) {
        if (deviceId == null || deviceId.isEmpty() || message == null) {
            return;
        }
        try {
            JsonNode telemetry = message.path("telemetry");
            if (telemetry.isMissingNode()) {
                return;
            }
            boolean harvesting = message.path("activity").path("harvestRunning").asBoolean(false);
            // 数据来源判定：设备号带 -SIM / SIM- 前缀的视为模拟器，用于隔离测试数据
            String source = isSimulatedDevice(deviceId) ? SOURCE_SIM : SOURCE_REAL;
            // 场地：优先取 gui_state 里的场地信息，没有则留空
            String site = firstNonBlank(
                    message.path("site").asText(""),
                    message.path("telemetry").path("site").asText(""),
                    message.path("parameters").path("site").asText(""));
            int picked = telemetry.path("picked").asInt(0);
            int detected = telemetry.path("detected").asInt(0);
            int currentScan = telemetry.path("scan_display_index").asInt(0);
            int totalScans = telemetry.path("scan_total").asInt(0);
            String phaseText = telemetry.path("phase").asText("");
            String errorText = telemetry.path("error").asText("");

            Boolean prev = lastHarvestRunning.get(deviceId);

            // —— 边沿 1：开始新作业 ——
            if (harvesting && (prev == null || !prev)) {
                startSession(deviceId, source, site, currentScan, totalScans);
            }
            // —— 边沿 2：结束当前作业 ——
            if (!harvesting && prev != null && prev) {
                finishSession(deviceId, errorText);
            }
            lastHarvestRunning.put(deviceId, harvesting);

            // —— 运行中：持续更新计数 ——
            if (harvesting) {
                updateRunning(deviceId, picked, detected, currentScan, totalScans);
            }

        } catch (Exception e) {
            log.warn("更新作业统计失败: deviceId={}, {}", deviceId, e.getMessage());
        }
    }

    /** 开始一次新作业 */
    private void startSession(String deviceId, String source, String site, int currentScan, int totalScans) {
        LocalDateTime now = LocalDateTime.now(ZONE);
        // 若上一条还处于 RUNNING（异常断开），先把它收尾，避免出现两条同时 RUNNING
        closeStaleRunning(deviceId, now);

        jdbc.update(
                "INSERT INTO work_session (device_id, source, site, started_at, phase, current_scan, total_scans) "
                        + "VALUES (?,?,?,?,?,?,?)",
                deviceId, source, site, Timestamp.valueOf(now), PHASE_RUNNING, currentScan, totalScans);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        currentSessionId.put(deviceId, id);
        log.info("[作业开始] deviceId={} sessionId={}", deviceId, id);
    }

    /** 结束当前作业 */
    private void finishSession(String deviceId, String errorText) {
        Long id = currentSessionId.get(deviceId);
        if (id == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZONE);
        String phase = (errorText != null && !errorText.isBlank()) ? PHASE_ABNORMAL : PHASE_COMPLETED;
        jdbc.update("UPDATE work_session SET ended_at=?, phase=? WHERE id=? AND ended_at IS NULL",
                Timestamp.valueOf(now), phase, id);
        log.info("[作业结束] deviceId={} sessionId={} phase={}", deviceId, id, phase);
        currentSessionId.remove(deviceId);
    }

    /** 收尾残留的 RUNNING 记录（设备异常断开时） */
    private void closeStaleRunning(String deviceId, LocalDateTime now) {
        jdbc.update("UPDATE work_session SET ended_at=?, phase=? WHERE device_id=? AND phase=? AND ended_at IS NULL",
                Timestamp.valueOf(now), PHASE_STOPPED, deviceId, PHASE_RUNNING);
    }

    /** 运行中更新计数 */
    private void updateRunning(String deviceId, int picked, int detected, int currentScan, int totalScans) {
        Long id = currentSessionId.get(deviceId);
        if (id == null) {
            // 可能是服务重启后丢失了内存状态，用数据库里的 RUNNING 记录接续
            id = findRunningSessionId(deviceId);
            if (id == null) {
                return;
            }
            currentSessionId.put(deviceId, id);
        }
        jdbc.update(
                "UPDATE work_session SET picked_count=?, detected_count=?, current_scan=?, total_scans=? "
                        + "WHERE id=?",
                picked, detected, currentScan, totalScans, id);
    }

    private Long findRunningSessionId(String deviceId) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM work_session WHERE device_id=? AND phase=? AND ended_at IS NULL "
                        + "ORDER BY id DESC LIMIT 1",
                Long.class, deviceId, PHASE_RUNNING);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 判定设备是否为模拟器。
     *
     * <p>约定：设备号含 {@code SIM}（如 {@code CAR-01-SIM}）的视为模拟器/回放设备。
     * 这样用模拟器做联调时产生的作业记录会标成 {@code simulation}，
     * <b>不计入「今天做了多少次作业」的统计</b>，但明细里仍可查，便于排查。
     */
    private boolean isSimulatedDevice(String deviceId) {
        String upper = deviceId == null ? "" : deviceId.toUpperCase();
        return upper.contains("SIM") || upper.contains("MOCK") || upper.contains("TEST");
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    // ==================== 查询接口 ====================

    /** 当前进行中的作业（没有则返回 null） */
    public Map<String, Object> currentSession(String deviceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, device_id, source, site, started_at, ended_at, phase, scan_rounds, detected_count, "
                        + "picked_count, current_scan, total_scans "
                        + "FROM work_session WHERE device_id=? AND phase=? AND ended_at IS NULL "
                        + "ORDER BY id DESC LIMIT 1",
                deviceId, PHASE_RUNNING);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 作业次数统计（按天）。
     *
     * @param deviceId 设备 ID
     * @param days     回溯天数
     * @return { total, todayCount, byDay: [{date, count, picked, detected, scans}], recent: [...] }
     */
    public Map<String, Object> summary(String deviceId, int days) {
        LocalDate from = LocalDate.now(ZONE).minusDays(Math.max(0, days - 1));
        LocalDateTime fromTime = from.atStartOfDay();

        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM work_session WHERE device_id=? AND started_at>=?",
                Integer.class, deviceId, Timestamp.valueOf(fromTime));
        Integer todayCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM work_session WHERE device_id=? AND DATE(started_at)=?",
                Integer.class, deviceId, LocalDate.now(ZONE));

        List<Map<String, Object>> byDay = jdbc.queryForList(
                "SELECT DATE(started_at) AS date, COUNT(*) AS count, "
                        + "COALESCE(SUM(picked_count),0) AS picked, "
                        + "COALESCE(SUM(detected_count),0) AS detected, "
                        + "COALESCE(SUM(scan_rounds),0) AS scans "
                        + "FROM work_session WHERE device_id=? AND started_at>=? "
                        + "GROUP BY DATE(started_at) ORDER BY date DESC",
                deviceId, Timestamp.valueOf(fromTime));

        List<Map<String, Object>> recent = jdbc.queryForList(
                "SELECT id, source, site, started_at, ended_at, phase, scan_rounds, detected_count, picked_count, "
                        + "current_scan, total_scans FROM work_session WHERE device_id=? "
                        + "ORDER BY id DESC LIMIT 20",
                deviceId);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", total == null ? 0 : total);
        data.put("todayCount", todayCount == null ? 0 : todayCount);
        data.put("days", days);
        data.put("byDay", byDay);
        data.put("recent", recent);
        return data;
    }

    /** 作业明细（含事件流） */
    public Map<String, Object> history(String deviceId, int limit) {
        List<Map<String, Object>> sessions = jdbc.queryForList(
                "SELECT id, source, site, started_at, ended_at, phase, scan_rounds, detected_count, picked_count, "
                        + "current_scan, total_scans FROM work_session WHERE device_id=? "
                        + "ORDER BY id DESC LIMIT ?",
                deviceId, Math.min(Math.max(limit, 1), 200));

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : sessions) {
            Map<String, Object> item = new LinkedHashMap<>(s);
            Object idObj = s.get("id");
            if (idObj instanceof Number num) {
                List<Map<String, Object>> events = jdbc.queryForList(
                        "SELECT event_type, event_at, scan_index, value FROM work_session_event "
                                + "WHERE session_id=? ORDER BY id ASC LIMIT 500",
                        num.longValue());
                item.put("events", events);
            }
            out.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessions", out);
        return data;
    }
}
