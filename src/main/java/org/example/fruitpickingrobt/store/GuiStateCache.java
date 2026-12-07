package org.example.fruitpickingrobt.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * GUI 全量状态（gui_state）最新态缓存
 *
 * 存什么：
 *   gui:state:{deviceId}   设备 GUI 上报的最新一帧 gui_state 原始 JSON
 *   内含 telemetry（任务阶段 / 计数 / 设备连接 / 机械臂）/ display / navigation /
 *   images / logs / activity 等，是「整机状态」的权威展示来源。
 *
 * 与旧协议状态的区别：
 *   旧协议 status/telemetry 派生状态仍由 DeviceTelemetryService 落 location_records
 *   gui:state:{deviceId}     新版 GUI 全量快照（权威展示来源）
 *   两者分开存，互不覆盖 —— 依据《机器人云端同步字段说明》：
 *   「GUI 状态为权威展示来源，旧 telemetry 用于兼容，不覆盖已收到的新版 GUI 同名展示值」。
 *
 * 为什么只存最新态、不落库：
 *   gui_state 是约 1Hz 的「全量替换快照」，每条都是完整状态而非增量。
 *   落库等于 86400 条/天/设备，且历史价值为零（要看历史应看 gui_log）。
 *   这与设备端策略一致 —— 文档写明「GUI 全量状态和各图像通道只缓存最新值」。
 *
 * 为什么设 TTL（60 秒）：
 *   设备断线后不应该永远显示"运行中"。TTL 到期 key 自动消失，
 *   接口返回空，前端据此显示"设备离线"，比手动清理僵尸数据可靠得多。
 *
 * ── 关于失败处理 ──────────────────────────────────────
 *   - 写失败 → 只打日志，不抛异常。状态同时广播给了前端，缓存失败不影响实时显示。
 *   - 读失败 → 返回 Optional.empty()，前端显示"设备离线"，与其他异常表现一致。
 *   绝不做内存兜底 —— 一旦 Redis 没配好要立刻在页面上暴露，而不是掩盖成"看起来正常"。
 */
@Component
@Slf4j
public class GuiStateCache {

    private static final String PREFIX = "gui:state:";
    private static final Duration TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public GuiStateCache(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    /**
     * 写入整机 GUI 最新态。
     * 每条 gui_state 都会调用，一次 SET，O(1)。
     */
    public void save(String deviceId, ObjectNode json) {
        if (deviceId == null || deviceId.isEmpty() || json == null) {
            return;
        }
        try {
            redis.opsForValue().set(PREFIX + deviceId, json.toString(), TTL);
        } catch (Exception e) {
            log.warn("写 Redis GUI 状态失败: deviceId={}, {}", deviceId, e.getMessage());
        }
    }

    /** 读取整机 GUI 最新态 */
    public Optional<JsonNode> read(String deviceId) {
        if (deviceId == null || deviceId.isEmpty()) {
            return Optional.empty();
        }
        try {
            String json = redis.opsForValue().get(PREFIX + deviceId);
            if (json != null) {
                return Optional.of(objectMapper.readTree(json));
            }
        } catch (Exception e) {
            log.warn("读 Redis GUI 状态失败: deviceId={}, {}", deviceId, e.getMessage());
        }
        return Optional.empty();
    }
}
