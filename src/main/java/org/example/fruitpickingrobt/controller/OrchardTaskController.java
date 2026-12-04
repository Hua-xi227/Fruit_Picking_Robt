package org.example.fruitpickingrobt.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 果园作业路线接口（示教保存 → 作业加载）
 *
 * 数据结构严格遵循《机器人云端同步字段说明》第 7 节 route：
 *   - 坐标采用路线局部平面系：x 向东、y 向北，单位 m
 *   - origin_lat / origin_lon 为 WGS84 原点
 *   - lanes[] 按执行顺序排列；path[] 为展开后的完整执行轨迹
 *   - 经纬度按规范公式由局部坐标反算：
 *       lat = origin_lat + degrees(y / 6378137)
 *       lng = origin_lon + degrees(x / (6378137 * cos(radians(origin_lat))))
 *
 * 存储：
 *   orchard_tasks      完整 route 原样存 route_json（允许额外键），另存关键标量
 *   orchard_task_rows  lanes 展开（含反算经纬度），便于查询与地图使用
 *
 * 统一返回：{"success":200,"errorMsg":null,"data":...}
 */
@RestController
@RequestMapping("/api/orchard")
public class OrchardTaskController {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final double EARTH_R = 6378137.0;
    private static final String NOT_FOUND = "任务不存在";

    @Resource
    private JdbcTemplate jdbc;

    @Resource
    private ObjectMapper objectMapper;

    // ====================== 1. 创建路线（示教保存） ======================

    @PostMapping("/tasks")
    @Transactional
    public Map<String, Object> create(@RequestBody JsonNode body) {
        try {
            String name = text(body, "name");
            if (name == null || name.isBlank()) {
                return fail(400, "name 不能为空");
            }
            String deviceId = text(body, "deviceId");
            if (deviceId == null || deviceId.isBlank()) {
                deviceId = "CAR-01";
            }
            JsonNode route = body.get("route");
            if (route == null || !route.isObject()) {
                return fail(400, "route 不能为空（需符合规范第 7 节结构）");
            }

            RouteParsed rp = parseRoute(route);
            final RouteParsed parsed = rp;
            final LocalDateTime now = LocalDateTime.now(ZONE);
            // lambda 捕获要求 effectively final
            final String fName = name;
            final String fDeviceId = deviceId;
            final String fNote = text(body, "note");

            String sql = "INSERT INTO orchard_tasks "
                    + "(name, device_id, status, note, origin_lat, origin_lon, interval_m, start_offset_m, "
                    + " end_margin_m, single_side_harvest, double_pass, pass_count, road_count, preview_only, "
                    + " lane_count, path_point_count, total_distance_m, route_json, created_at, updated_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
                int i = 1;
                ps.setString(i++, fName);
                ps.setString(i++, fDeviceId);
                ps.setString(i++, "ready");
                ps.setString(i++, fNote);
                ps.setDouble(i++, parsed.originLat);
                ps.setDouble(i++, parsed.originLon);
                setNullableDouble(ps, i++, parsed.intervalM);
                setNullableDouble(ps, i++, parsed.startOffsetM);
                setNullableDouble(ps, i++, parsed.endMarginM);
                setNullableBool(ps, i++, parsed.singleSideHarvest);
                setNullableBool(ps, i++, parsed.doublePass);
                setNullableInt(ps, i++, parsed.passCount);
                setNullableInt(ps, i++, parsed.roadCount);
                ps.setInt(i++, parsed.previewOnly ? 1 : 0);
                ps.setInt(i++, parsed.lanes.size());
                ps.setInt(i++, parsed.pathPoints);
                ps.setDouble(i++, parsed.totalDistanceM);
                ps.setString(i++, parsed.routeJson);
                ps.setObject(i++, now);
                ps.setObject(i, now);
                return ps;
            }, kh);

            long taskId = kh.getKey() == null ? 0L : kh.getKey().longValue();
            insertLanes(taskId, parsed);
            return ok(detailOf(taskId));
        } catch (IllegalArgumentException e) {
            return fail(400, e.getMessage());
        } catch (Exception e) {
            return fail(500, "创建失败: " + e.getMessage());
        }
    }

    // ====================== 2. 路线列表 ======================

    @GetMapping("/tasks")
    public Map<String, Object> list() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, name, device_id, status, note, origin_lat, origin_lon, "
                            + "lane_count, path_point_count, road_count, pass_count, total_distance_m, preview_only, "
                            + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at, "
                            + "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at "
                            + "FROM orchard_tasks ORDER BY id DESC");
            List<Map<String, Object>> data = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                data.add(toTaskDto(r));
            }
            return ok(data);
        } catch (Exception e) {
            return fail(500, "查询失败: " + e.getMessage());
        }
    }

    // ====================== 3. 路线详情（含完整 route + lanes） ======================

    @GetMapping("/tasks/{id}")
    public Map<String, Object> detail(@PathVariable long id) {
        try {
            Map<String, Object> dto = detailOf(id);
            if (dto == null) {
                return fail(404, NOT_FOUND);
            }
            return ok(dto);
        } catch (Exception e) {
            return fail(500, "查询失败: " + e.getMessage());
        }
    }

    // ====================== 4. 更新（改名/状态/整条 route） ======================

    @PutMapping("/tasks/{id}")
    @Transactional
    public Map<String, Object> update(@PathVariable long id, @RequestBody JsonNode body) {
        try {
            List<Map<String, Object>> exists = jdbc.queryForList(
                    "SELECT id FROM orchard_tasks WHERE id = ?", id);
            if (exists.isEmpty()) {
                return fail(404, NOT_FOUND);
            }

            List<String> sets = new ArrayList<>();
            List<Object> args = new ArrayList<>();

            String name = text(body, "name");
            if (name != null && !name.isBlank()) {
                sets.add("name = ?");
                args.add(name);
            }
            String deviceId = text(body, "deviceId");
            if (deviceId != null && !deviceId.isBlank()) {
                sets.add("device_id = ?");
                args.add(deviceId);
            }
            if (body.has("note")) {
                sets.add("note = ?");
                args.add(text(body, "note"));
            }
            String status = text(body, "status");
            if (status != null && !status.isBlank()) {
                if (!List.of("draft", "ready", "running", "done").contains(status)) {
                    return fail(400, "status 只能是 draft/ready/running/done");
                }
                sets.add("status = ?");
                args.add(status);
            }

            RouteParsed parsed = null;
            if (body.has("route")) {
                JsonNode route = body.get("route");
                if (route == null || !route.isObject()) {
                    return fail(400, "route 必须是对象");
                }
                parsed = parseRoute(route);
                sets.add("origin_lat = ?");
                args.add(parsed.originLat);
                sets.add("origin_lon = ?");
                args.add(parsed.originLon);
                sets.add("interval_m = ?");
                args.add(parsed.intervalM);
                sets.add("start_offset_m = ?");
                args.add(parsed.startOffsetM);
                sets.add("end_margin_m = ?");
                args.add(parsed.endMarginM);
                sets.add("single_side_harvest = ?");
                args.add(parsed.singleSideHarvest);
                sets.add("double_pass = ?");
                args.add(parsed.doublePass);
                sets.add("pass_count = ?");
                args.add(parsed.passCount);
                sets.add("road_count = ?");
                args.add(parsed.roadCount);
                sets.add("preview_only = ?");
                args.add(parsed.previewOnly ? 1 : 0);
                sets.add("lane_count = ?");
                args.add(parsed.lanes.size());
                sets.add("path_point_count = ?");
                args.add(parsed.pathPoints);
                sets.add("total_distance_m = ?");
                args.add(parsed.totalDistanceM);
                sets.add("route_json = ?");
                args.add(parsed.routeJson);
            }

            sets.add("updated_at = ?");
            args.add(LocalDateTime.now(ZONE));

            args.add(id);
            jdbc.update("UPDATE orchard_tasks SET " + String.join(", ", sets) + " WHERE id = ?", args.toArray());

            if (parsed != null) {
                jdbc.update("DELETE FROM orchard_task_rows WHERE task_id = ?", id);
                insertLanes(id, parsed);
            }
            return ok(detailOf(id));
        } catch (IllegalArgumentException e) {
            return fail(400, e.getMessage());
        } catch (Exception e) {
            return fail(500, "更新失败: " + e.getMessage());
        }
    }

    // ====================== 5. 删除 ======================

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

    // ====================== route 解析（规范第 7 节） ======================

    /** 解析并校验 route，同时算出反算经纬度、长度等派生值 */
    private RouteParsed parseRoute(JsonNode route) {
        double originLat = requireNumber(route, "origin_lat", "route.origin_lat");
        double originLon = requireNumber(route, "origin_lon", "route.origin_lon");
        if (originLat < -90 || originLat > 90) {
            throw new IllegalArgumentException("route.origin_lat 必须在 -90 ~ 90 之间");
        }
        if (originLon < -180 || originLon > 180) {
            throw new IllegalArgumentException("route.origin_lon 必须在 -180 ~ 180 之间");
        }

        JsonNode lanesNode = route.get("lanes");
        if (lanesNode == null || !lanesNode.isArray() || lanesNode.size() == 0) {
            throw new IllegalArgumentException("route.lanes 不能为空（至少 1 个访问段）");
        }

        RouteParsed p = new RouteParsed();
        p.originLat = originLat;
        p.originLon = originLon;
        p.intervalM = optDouble(route, "interval_m");
        p.startOffsetM = optDouble(route, "start_offset_m");
        p.endMarginM = optDouble(route, "end_margin_m");
        p.singleSideHarvest = optBool(route, "single_side_harvest");
        p.doublePass = optBool(route, "double_pass");
        p.passCount = optInt(route, "pass_count");
        p.roadCount = optInt(route, "road_count");
        p.previewOnly = optBool(route, "preview_only") != null && optBool(route, "preview_only");

        // path 点数（可为空）
        JsonNode pathNode = route.get("path");
        p.pathPoints = (pathNode != null && pathNode.isArray()) ? pathNode.size() : 0;

        for (int i = 0; i < lanesNode.size(); i++) {
            JsonNode lane = lanesNode.get(i);
            if (!lane.isObject()) {
                throw new IllegalArgumentException("route.lanes[" + i + "] 必须是对象");
            }
            double[] s = pair(lane, "start", "route.lanes[" + i + "].start");
            double[] e = pair(lane, "end", "route.lanes[" + i + "].end");

            LaneRow row = new LaneRow();
            row.laneIndex = i;
            row.laneId = optInt(lane, "id") == null ? (i + 1) : optInt(lane, "id");
            row.visitIndex = optInt(lane, "visit_index");
            row.roadId = optInt(lane, "road_id");
            row.passNumber = optInt(lane, "pass_number");
            row.driveDirection = optInt(lane, "drive_direction");
            row.startX = s[0];
            row.startY = s[1];
            row.endX = e[0];
            row.endY = e[1];

            double[] rs = pairOrNull(lane, "recorded_start");
            double[] re = pairOrNull(lane, "recorded_end");
            if (rs != null) {
                row.recStartX = rs[0];
                row.recStartY = rs[1];
            }
            if (re != null) {
                row.recEndX = re[0];
                row.recEndY = re[1];
            }
            row.startIndex = optInt(lane, "start_index");
            row.endIndex = optInt(lane, "end_index");
            row.stopDistances = lane.has("stop_distances") && lane.get("stop_distances").isArray()
                    ? lane.get("stop_distances").toString() : null;

            double[] hs = pairOrNull(lane, "harvest_start");
            double[] he = pairOrNull(lane, "harvest_end");
            if (hs != null) {
                row.harvestStartX = hs[0];
                row.harvestStartY = hs[1];
            }
            if (he != null) {
                row.harvestEndX = he[0];
                row.harvestEndY = he[1];
            }

            // 规范公式反算经纬度
            row.startLat = localToLat(originLat, row.startY);
            row.startLng = localToLng(originLat, originLon, row.startX);
            row.endLat = localToLat(originLat, row.endY);
            row.endLng = localToLng(originLat, originLon, row.endX);
            row.lengthM = Math.hypot(row.endX - row.startX, row.endY - row.startY);

            p.lanes.add(row);
        }

        // 总长度：有 path 就按 path 折线算，否则按 lanes 求和
        double dist = 0;
        if (p.pathPoints >= 2) {
            dist = polylineLength(pathNode);
        } else {
            for (LaneRow r : p.lanes) {
                dist += r.lengthM;
            }
        }
        p.totalDistanceM = Math.round(dist * 100) / 100.0;

        try {
            p.routeJson = objectMapper.writeValueAsString(route);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("route 序列化失败: " + e.getMessage());
        }
        return p;
    }

    /** lat = origin_lat + degrees(y / 6378137) */
    private double localToLat(double originLat, double y) {
        return originLat + Math.toDegrees(y / EARTH_R);
    }

    /** lng = origin_lon + degrees(x / (6378137 * cos(radians(origin_lat)))) */
    private double localToLng(double originLat, double originLon, double x) {
        return originLon + Math.toDegrees(x / (EARTH_R * Math.cos(Math.toRadians(originLat))));
    }

    private double polylineLength(JsonNode path) {
        double sum = 0;
        JsonNode prev = null;
        for (JsonNode pt : path) {
            if (prev != null) {
                double dx = pt.path("x").asDouble(0) - prev.path("x").asDouble(0);
                double dy = pt.path("y").asDouble(0) - prev.path("y").asDouble(0);
                sum += Math.hypot(dx, dy);
            }
            prev = pt;
        }
        return sum;
    }

    // ====================== 落库 / 读取 ======================

    private void insertLanes(long taskId, RouteParsed p) {
        List<Object[]> batch = new ArrayList<>();
        for (LaneRow r : p.lanes) {
            batch.add(new Object[]{
                    taskId, r.laneIndex, r.laneId, r.visitIndex, r.roadId, r.passNumber, r.driveDirection,
                    r.startX, r.startY, r.endX, r.endY,
                    r.recStartX, r.recStartY, r.recEndX, r.recEndY,
                    r.startIndex, r.endIndex, r.stopDistances,
                    r.harvestStartX, r.harvestStartY, r.harvestEndX, r.harvestEndY,
                    r.startLat, r.startLng, r.endLat, r.endLng, r.lengthM
            });
        }
        jdbc.batchUpdate("INSERT INTO orchard_task_rows "
                        + "(task_id, lane_index, lane_id, visit_index, road_id, pass_number, drive_direction, "
                        + " start_x, start_y, end_x, end_y, rec_start_x, rec_start_y, rec_end_x, rec_end_y, "
                        + " start_index, end_index, stop_distances, harvest_start_x, harvest_start_y, "
                        + " harvest_end_x, harvest_end_y, start_lat, start_lng, end_lat, end_lng, length_m) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                batch);
    }

    private Map<String, Object> detailOf(long id) {
        List<Map<String, Object>> tasks = jdbc.queryForList(
                "SELECT id, name, device_id, status, note, origin_lat, origin_lon, interval_m, start_offset_m, "
                        + "end_margin_m, single_side_harvest, double_pass, pass_count, road_count, preview_only, "
                        + "lane_count, path_point_count, total_distance_m, route_json, "
                        + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at, "
                        + "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') AS updated_at "
                        + "FROM orchard_tasks WHERE id = ?", id);
        if (tasks.isEmpty()) {
            return null;
        }
        Map<String, Object> src = tasks.get(0);
        Map<String, Object> dto = toTaskDto(src);

        // route 原样返回（规范结构）
        try {
            String json = (String) src.get("route_json");
            dto.put("route", json == null ? null : objectMapper.readTree(json));
        } catch (Exception e) {
            dto.put("route", null);
        }

        List<Map<String, Object>> lanes = jdbc.queryForList(
                "SELECT lane_index, lane_id, visit_index, road_id, pass_number, drive_direction, "
                        + "start_x, start_y, end_x, end_y, rec_start_x, rec_start_y, rec_end_x, rec_end_y, "
                        + "start_index, end_index, stop_distances, harvest_start_x, harvest_start_y, "
                        + "harvest_end_x, harvest_end_y, start_lat, start_lng, end_lat, end_lng, length_m "
                        + "FROM orchard_task_rows WHERE task_id = ? ORDER BY lane_index", id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : lanes) {
            Map<String, Object> lane = new LinkedHashMap<>();
            lane.put("laneIndex", r.get("lane_index"));
            lane.put("id", r.get("lane_id"));
            lane.put("visitIndex", r.get("visit_index"));
            lane.put("roadId", r.get("road_id"));
            lane.put("passNumber", r.get("pass_number"));
            lane.put("driveDirection", r.get("drive_direction"));
            lane.put("start", List.of(r.get("start_x"), r.get("start_y")));
            lane.put("end", List.of(r.get("end_x"), r.get("end_y")));
            lane.put("recordedStart", r.get("rec_start_x") == null ? null
                    : List.of(r.get("rec_start_x"), r.get("rec_start_y")));
            lane.put("recordedEnd", r.get("rec_end_x") == null ? null
                    : List.of(r.get("rec_end_x"), r.get("rec_end_y")));
            lane.put("startIndex", r.get("start_index"));
            lane.put("endIndex", r.get("end_index"));
            Object sd = r.get("stop_distances");
            if (sd instanceof String && !((String) sd).isBlank()) {
                try {
                    lane.put("stopDistances", objectMapper.readTree((String) sd));
                } catch (Exception ignored) {
                    lane.put("stopDistances", null);
                }
            } else {
                lane.put("stopDistances", null);
            }
            lane.put("harvestStart", r.get("harvest_start_x") == null ? null
                    : List.of(r.get("harvest_start_x"), r.get("harvest_start_y")));
            lane.put("harvestEnd", r.get("harvest_end_x") == null ? null
                    : List.of(r.get("harvest_end_x"), r.get("harvest_end_y")));
            // 反算经纬度（规范公式），供地图直接使用
            lane.put("startLat", r.get("start_lat"));
            lane.put("startLng", r.get("start_lng"));
            lane.put("endLat", r.get("end_lat"));
            lane.put("endLng", r.get("end_lng"));
            lane.put("lengthM", r.get("length_m"));
            out.add(lane);
        }
        dto.put("lanes", out);
        return dto;
    }

    private Map<String, Object> toTaskDto(Map<String, Object> t) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", t.get("id"));
        dto.put("name", t.get("name"));
        dto.put("deviceId", t.get("device_id"));
        dto.put("status", t.get("status"));
        dto.put("note", t.get("note"));
        dto.put("originLat", t.get("origin_lat"));
        dto.put("originLon", t.get("origin_lon"));
        dto.put("intervalM", t.get("interval_m"));
        dto.put("startOffsetM", t.get("start_offset_m"));
        dto.put("endMarginM", t.get("end_margin_m"));
        dto.put("singleSideHarvest", t.get("single_side_harvest"));
        dto.put("doublePass", t.get("double_pass"));
        dto.put("passCount", t.get("pass_count"));
        dto.put("roadCount", t.get("road_count"));
        dto.put("previewOnly", t.get("preview_only"));
        dto.put("laneCount", t.get("lane_count"));
        dto.put("pathPointCount", t.get("path_point_count"));
        dto.put("totalDistanceM", t.get("total_distance_m"));
        dto.put("createdAt", t.get("created_at"));
        dto.put("updatedAt", t.get("updated_at"));
        return dto;
    }

    // ====================== 通用工具 ======================

    private String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private double requireNumber(JsonNode n, String field, String label) {
        JsonNode v = n.get(field);
        if (v == null || !v.isNumber()) {
            throw new IllegalArgumentException(label + " 必须是数字");
        }
        return v.asDouble();
    }

    private Double optDouble(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return (v == null || v.isNull() || !v.isNumber()) ? null : v.asDouble();
    }

    private Integer optInt(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return (v == null || v.isNull() || !v.isNumber()) ? null : v.asInt();
    }

    private Boolean optBool(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return (v == null || v.isNull() || !v.isBoolean()) ? null : v.asBoolean();
    }

    private double[] pair(JsonNode n, String field, String label) {
        double[] p = pairOrNull(n, field);
        if (p == null) {
            throw new IllegalArgumentException(label + " 必须是 [x, y] 两个数字");
        }
        return p;
    }

    private double[] pairOrNull(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isArray() || v.size() < 2
                || !v.get(0).isNumber() || !v.get(1).isNumber()) {
            return null;
        }
        return new double[]{v.get(0).asDouble(), v.get(1).asDouble()};
    }

    private void setNullableDouble(PreparedStatement ps, int idx, Double v) throws java.sql.SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.DECIMAL);
        } else {
            ps.setDouble(idx, v);
        }
    }

    private void setNullableInt(PreparedStatement ps, int idx, Integer v) throws java.sql.SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.INTEGER);
        } else {
            ps.setInt(idx, v);
        }
    }

    private void setNullableBool(PreparedStatement ps, int idx, Boolean v) throws java.sql.SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.TINYINT);
        } else {
            ps.setInt(idx, v ? 1 : 0);
        }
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

    // ====================== 内部数据结构 ======================

    private static class RouteParsed {
        double originLat;
        double originLon;
        Double intervalM;
        Double startOffsetM;
        Double endMarginM;
        Boolean singleSideHarvest;
        Boolean doublePass;
        Integer passCount;
        Integer roadCount;
        boolean previewOnly;
        int pathPoints;
        double totalDistanceM;
        String routeJson;
        final List<LaneRow> lanes = new ArrayList<>();
    }

    private static class LaneRow {
        int laneIndex;
        int laneId;
        Integer visitIndex;
        Integer roadId;
        Integer passNumber;
        Integer driveDirection;
        double startX;
        double startY;
        double endX;
        double endY;
        Double recStartX;
        Double recStartY;
        Double recEndX;
        Double recEndY;
        Integer startIndex;
        Integer endIndex;
        String stopDistances;
        Double harvestStartX;
        Double harvestStartY;
        Double harvestEndX;
        Double harvestEndY;
        double startLat;
        double startLng;
        double endLat;
        double endLng;
        double lengthM;
    }
}
