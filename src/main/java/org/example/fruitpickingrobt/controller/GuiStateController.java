package org.example.fruitpickingrobt.controller;

import com.fasterxml.jackson.databind.JsonNode;
import org.example.fruitpickingrobt.entity.Result;
import org.example.fruitpickingrobt.store.GuiFrameCache;
import org.example.fruitpickingrobt.store.GuiStateCache;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GUI 全量状态与图像通道查询接口
 *
 *   GET /api/gui-state/{deviceId}/latest        整机 GUI 最新状态快照
 *   GET /api/gui-frame/{deviceId}/{channel}     某通道最新图像帧
 *
 * 用途：
 *   1) 网页打开时立刻拿到当前状态与画面，不用等 WebSocket 的下一帧；
 *   2) WebSocket 断开时前端降级轮询这些接口，界面不至于白屏；
 *   3) 排障时可以直接 curl 看后端到底有没有收到设备上报。
 *
 * 数据来源：
 *   状态 → Redis gui:state:{deviceId}（TTL 60 秒）
 *   图像 → 内存 GuiFrameCache（三通道各存最新一帧，按 channel 分格）
 *
 * 鉴权：与 /api/control 同策略，不在 ignore-paths 内，需携带 JWT。
 */
@RestController
@RequestMapping("/api/gui")
public class GuiStateController {

    private final GuiStateCache guiStateCache;
    private final GuiFrameCache guiFrameCache;

    public GuiStateController(GuiStateCache guiStateCache, GuiFrameCache guiFrameCache) {
        this.guiStateCache = guiStateCache;
        this.guiFrameCache = guiFrameCache;
    }

    /**
     * 整机 GUI 最新状态快照。
     *
     * @param deviceId 设备 ID（大小写需与设备端上报完全一致，如 CAR-01）
     * @return gui_state 原始 JSON；无数据时 data 为 null（设备未上报或已离线），不是错误
     */
    @GetMapping("/{deviceId}/state")
    public Result<?> state(@PathVariable String deviceId) {
        JsonNode state = guiStateCache.read(deviceId).orElse(null);
        return Result.success(state);
    }

    /**
     * 某通道最新图像帧。
     *
     * @param deviceId 设备 ID
     * @param channel  camera / detection / navigation
     * @return { image(Base64), capturedAt, width, height }；无帧时 data 为 null
     */
    @GetMapping("/{deviceId}/frame/{channel}")
    public Result<?> frame(@PathVariable String deviceId, @PathVariable String channel) {
        GuiFrameCache.Frame frame = guiFrameCache.get(deviceId, channel);
        if (frame == null || frame.isEmpty()) {
            return Result.success(null);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("channel", channel);
        data.put("image", frame.image());
        data.put("capturedAt", frame.capturedAt());
        data.put("width", frame.width());
        data.put("height", frame.height());
        return Result.success(data);
    }

    /**
     * 三通道可用性一览（对应 gui_state.images.*.available）。
     * 供前端判断该显示画面还是显示占位。
     */
    @GetMapping("/{deviceId}/frames")
    public Result<?> frames(@PathVariable String deviceId) {
        Map<String, Object> data = new LinkedHashMap<>();
        for (String channel : new String[]{
                GuiFrameCache.CH_CAMERA, GuiFrameCache.CH_DETECTION, GuiFrameCache.CH_NAVIGATION}) {
            GuiFrameCache.Frame f = guiFrameCache.get(deviceId, channel);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("available", f != null && !f.isEmpty());
            item.put("capturedAt", f == null ? null : f.capturedAt());
            data.put(channel, item);
        }
        return Result.success(data);
    }
}
