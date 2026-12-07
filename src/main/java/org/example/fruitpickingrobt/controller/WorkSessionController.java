package org.example.fruitpickingrobt.controller;

import org.example.fruitpickingrobt.entity.Result;
import org.example.fruitpickingrobt.service.telemetry.WorkSessionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 采摘作业统计接口
 *
 *   GET /api/work-session/{deviceId}/current          当前进行中的作业
 *   GET /api/work-session/{deviceId}/summary?days=30  作业次数统计（按天）
 *   GET /api/work-session/{deviceId}/history?limit=50  作业明细（含事件流）
 *
 * 数据来源：设备 GUI 上报的 gui_state，由 WorkSessionService 自动落 work_session 表，
 * 设备端无需任何改动。
 */
@RestController
@RequestMapping("/api/work-session")
public class WorkSessionController {

    private final WorkSessionService workSessionService;

    public WorkSessionController(WorkSessionService workSessionService) {
        this.workSessionService = workSessionService;
    }

    /** 当前进行中的作业；没有则 data 为 null */
    @GetMapping("/{deviceId}/current")
    public Result<?> current(@PathVariable String deviceId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("session", workSessionService.currentSession(deviceId));
        return Result.success(data);
    }

    /**
     * 作业次数统计。
     *
     * @param days 回溯天数，默认 30
     * @return { total, todayCount, byDay:[{date,count,picked,detected,scans}], recent:[...] }
     */
    @GetMapping("/{deviceId}/summary")
    public Result<?> summary(@PathVariable String deviceId,
                              @RequestParam(value = "days", defaultValue = "30") int days) {
        return Result.success(workSessionService.summary(deviceId, days));
    }

    /** 作业明细（含每次扫描/识别/采摘的事件流） */
    @GetMapping("/{deviceId}/history")
    public Result<?> history(@PathVariable String deviceId,
                             @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return Result.success(workSessionService.history(deviceId, limit));
    }
}
