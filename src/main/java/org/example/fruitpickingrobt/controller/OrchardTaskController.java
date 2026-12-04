package org.example.fruitpickingrobt.controller;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 果园作业路线规划接口（示教保存 → 作业加载）
 *
 * 业务流程：
 *   1) 示教模式：小车实地走一遍果园，每行记录起点/终点经纬度
 *      → POST /api/orchard/tasks 保存成一条作业任务
 *   2) 作业模式：GET /api/orchard/tasks/{id} 加载路线
 *      → 小车按行自动行驶，前端地图画规划路线 + 实时位置 + 行号/进度
 *
 * 统一返回：{"success":200,"errorMsg":null,"data":...}
 *   success=200 成功；success=400 参数错误；success=404 任务不存在
 */
@RestController
@RequestMapping("/api/orchard")
public class OrchardTaskController {

    private static final String NOT_FOUND = "任务不存在";
    private static final java.time.ZoneId ZONE = java.time.ZoneId.of("Asia/Shanghai");

    @Resource
    private JdbcTemplate jdbc;

    // ====================== 1. 创建任务（示教保存） ======================

    @PostMapping("/tasks")
    @Transactional
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        try {
            String name = str(body.get("name"));
            if (name == null || name.isBlank()) {
                return fail(400, "name 不能为空");
            }
            String deviceId = str(body.get("deviceId"));
            if (deviceId == null || deviceId.isBlank()) {
                deviceId = "CAR-01";
            }
            String note = str(body.get("note"));
            List<Map<String, Object>> rows = parseRows(body.get("rows"));
            if (rows.isEmpty()) {
                return fail(400, "rows 不能为空（至少一行作业行）");
            }

            double distance = totalDistance(rows);
            final LocalDateTime now = LocalDateTime.now(ZONE);
            final String sql = "INSERT INTO orchard_tasks "
                    + "(name, device_id, status, row_count, total_distance_m, note, created_at, updated_at) "
                    + "VALUES (?,?,?,?,?,?,?,?)";
            final String fDevice = deviceId;
            final String fNote = note;
            final int rowCount = rows.size();
            final double fDistance = distance;

            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, name);
                ps.setString(2, fDevice);
                ps.setString(3, "ready");
                ps.setInt(4, rowCount);
                ps.setDouble(5, fDistance);
                ps.setString(6, fNote);
                ps.setObject(7, now);
                ps.setObject(8, now);
                return ps;
            }, kh);

            long taskId = kh.getKey() == null ? 0L : kh.getKey().longValue();
            insertRows(taskId, rows);
            return ok(detailOf(taskId));
        } catch (IllegalArgumentException e) {
            return fail(400, e.getMessage());
        } catch (Exception e) {
            return fail(500, "创建失败: " + e.getMessage());
        }
    }

    // ====================== 2. 任务列表 ======================

    @GetMapping("/tasks")
    public Map<String, Object> list() {
        try {
            List<Map<String, Object>> tasks = jdbc.queryForList(
                    "SELECT id, name, device_id, status, row_count, total_distance_m, note, "
                            + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at, "
                            + "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at "
                            + "FROM orchard_tasks ORDER BY id DESC");
            List<Map<String, Object>> data = new ArrayList<>();
            for (Map<String, Object> t : tasks) {
                data.add(toTaskDto(t));
            }
            return ok(data);
        } catch (Exception e) {
            return fail(500, "查询失败: " + e.getMessage());
        }
    }

    // ====================== 3. 任务详情（含所有作业行） ======================

    @GetMapping("/tasks/{id}")
    public Map<String, Object> detail(@PathVariable long id) {
        try {
            Map<String, Object> task = detailOf(id);
            if (task == null) {
                return fail(404, NOT_FOUND);
            }
            return ok(task);
        } catch (Exception e) {
            return fail(500, "查询失败: " + e.getMessage());
        }
    }

    // ====================== 4. 更新任务（重命名 / 改行 / 改状态） ======================

    @PutMapping("/tasks/{id}")
    @Transactional
    public Map<String, Object> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        try {
            List<Map<String, Object>> exists = jdbc.queryForList(
                    "SELECT id FROM orchard_tasks WHERE id = ?", id);
            if (exists.isEmpty()) {
                return fail(404, NOT_FOUND);
            }

            List<String> sets = new ArrayList<>();
            List<Object> args = new ArrayList<>();

            String name = str(body.get("name"));
            if (name != null && !name.isBlank()) {
                sets.add("name = ?");
                args.add(name);
            }
            String deviceId = str(body.get("deviceId"));
            if (deviceId != null && !deviceId.isBlank()) {
                sets.add("device_id = ?");
                args.add(deviceId);
            }
            String note = str(body.get("note"));
            if (body.containsKey("note")) {
                sets.add("note = ?");
                args.add(note);
            }
            String status = str(body.get("status"));
            if (status != null && !status.isBlank()) {
                if (!List.of("draft", "ready", "running", "done").contains(status)) {
                    return fail(400, "status 只能是 draft/ready/running/done");
                }
                sets.add("status = ?");
                args.add(status);
            }

            boolean replaceRows = body.containsKey("rows");
            List<Map<String, Object>> rows = replaceRows ? parseRows(body.get("rows")) : null;
            if (replaceRows) {
                if (rows == null || rows.isEmpty()) {
                    return fail(400, "rows 不能为空（如不想修改行列，请不传 rows 字段）");
                }
                sets.add("row_count = ?");
                args.add(rows.size());
                sets.add("total_distance_m = ?");
                args.add(totalDistance(rows));
            }

            sets.add("updated_at = ?");
            args.add(java.time.LocalDateTime.now(ZONE));

            if (!sets.isEmpty()) {
                args.add(id);
                jdbc.update("UPDATE orchard_tasks SET " + String.join(", ", sets) + " WHERE id = ?",
                        args.toArray());
            }
            if (replaceRows) {
                jdbc.update("DELETE FROM orchard_task_rows WHERE task_id = ?", id);
                insertRows(id, rows);
            }
            return ok(detailOf(id));
        } catch (IllegalArgumentException e) {
            return fail(400, e.getMessage());
        } catch (Exception e) {
            return fail(500, "更新失败: " + e.getMessage());
        }
    }

    // ====================== 5. 删除任务 ======================

    @DeleteMapping("/tasks/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        try {
            int n = jdbc.update("DELETE FROM orchard_tasks WHERE id = ?", id);
            if (n == 0) {
                return fail(404, NOT_FOUND);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("deletedId", id);
            return ok(data);
        } catch (Exception e) {
            return fail(500, "删除失败: " + e.getMessage());
        }
    }

    // ====================== 内部工具 ======================

    private Map<String, Object> detailOf(long id) {
        List<Map<String, Object>> tasks = jdbc.queryForList(
                "SELECT id, name, device_id, status, row_count, total_distance_m, note, "
                        + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at, "
                        + "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at "
                        + "FROM orchard_tasks WHERE id = ?", id);
        if (tasks.isEmpty()) {
            return null;
        }
        Map<String, Object> dto = toTaskDto(tasks.get(0));

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT row_index, start_lat, start_lng, end_lat, end_lng, heading, note "
                        + "FROM orchard_task_rows WHERE task_id = ? ORDER BY row_index", id);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("rowIndex", r.get("row_index"));
            item.put("startLat", r.get("start_lat"));
            item.put("startLng", r.get("start_lng"));
            item.put("endLat", r.get("end_lat"));
            item.put("endLng", r.get("end_lng"));
            item.put("heading", r.get("heading"));
            item.put("note", r.get("note"));
            list.add(item);
        }
        dto.put("rows", list);
        return dto;
    }

    private Map<String, Object> toTaskDto(Map<String, Object> t) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", t.get("id"));
        dto.put("name", t.get("name"));
        dto.put("deviceId", t.get("device_id"));
        dto.put("status", t.get("status"));
        dto.put("rowCount", t.get("row_count"));
        dto.put("totalDistanceM", t.get("total_distance_m"));
        dto.put("note", t.get("note"));
        dto.put("createdAt", t.get("created_at"));
        dto.put("updatedAt", t.get("updated_at"));
        return dto;
    }

    private List<Map<String, Object>> parseRows(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(raw instanceof List)) {
            return out;
        }
        int idx = 0;
        for (Object o : (List<?>) raw) {
            if (!(o instanceof Map)) {
                throw new IllegalArgumentException("rows[" + idx + "] 必须是对象");
            }
            Map<?, ?> m = (Map<?, ?>) o;
            double sLat = numLat(m.get("startLat"), "rows[" + idx + "].startLat");
            double sLng = numLng(m.get("startLng"), "rows[" + idx + "].startLng");
            double eLat = numLat(m.get("endLat"), "rows[" + idx + "].endLat");
            double eLng = numLng(m.get("endLng"), "rows[" + idx + "].endLng");
            Double heading = m.get("heading") == null ? null : numAny(m.get("heading"), "rows[" + idx + "].heading");

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rowIndex", idx);
            row.put("startLat", sLat);
            row.put("startLng", sLng);
            row.put("endLat", eLat);
            row.put("endLng", eLng);
            row.put("heading", heading);
            row.put("note", m.get("note") == null ? null : String.valueOf(m.get("note")));
            out.add(row);
            idx++;
        }
        return out;
    }

    private void insertRows(long taskId, List<Map<String, Object>> rows) {
        List<Object[]> batch = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            batch.add(new Object[]{
                    taskId,
                    r.get("rowIndex"),
                    r.get("startLat"),
                    r.get("startLng"),
                    r.get("endLat"),
                    r.get("endLng"),
                    r.get("heading"),
                    r.get("note")
            });
        }
        jdbc.batchUpdate("INSERT INTO orchard_task_rows "
                        + "(task_id, row_index, start_lat, start_lng, end_lat, end_lng, heading, note) "
                        + "VALUES (?,?,?,?,?,?,?,?)",
                batch);
    }

    /** 每行的直线距离之和（米），用 haversine */
    private double totalDistance(List<Map<String, Object>> rows) {
        double sum = 0;
        for (Map<String, Object> r : rows) {
            sum += haversine(
                    ((Number) r.get("startLat")).doubleValue(),
                    ((Number) r.get("startLng")).doubleValue(),
                    ((Number) r.get("endLat")).doubleValue(),
                    ((Number) r.get("endLng")).doubleValue());
        }
        return Math.round(sum * 100) / 100.0;
    }

    private double haversine(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.sqrt(a));
    }

    /** 纬度：-90 ~ 90 */
    private double numLat(Object v, String field) {
        double d = numAny(v, field);
        if (d < -90 || d > 90) {
            throw new IllegalArgumentException(field + " 纬度必须在 -90 ~ 90 之间");
        }
        return d;
    }

    /** 经度：-180 ~ 180 */
    private double numLng(Object v, String field) {
        double d = numAny(v, field);
        if (d < -180 || d > 180) {
            throw new IllegalArgumentException(field + " 经度必须在 -180 ~ 180 之间");
        }
        return d;
    }

    /** 普通数字（如 heading 方向角 0~360），不做经纬度范围限制 */
    private double numAny(Object v, String field) {
        if (v == null) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        try {
            return (v instanceof Number) ? ((Number) v).doubleValue() : Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " 必须是数字");
        }
    }

    private String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private Map<String, Object> ok(Object data) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", 200);
        resp.put("errorMsg", null);
        resp.put("data", data);
        return resp;
    }

    private Map<String, Object> fail(int code, String msg) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", code);
        resp.put("errorMsg", msg);
        resp.put("data", null);
        return resp;
    }
}
