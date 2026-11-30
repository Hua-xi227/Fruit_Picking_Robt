package org.example.fruitpickingrobt.service.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 机械臂参数桥接：把设备端按「旧版网页协议」上报的机械臂数据（WS /ws-location，
 * type=armParams / telemetry）自动转换并写入 arm_telemetry 表，
 * 供 GET /api/arm-telemetry/latest 与网页面板读取。
 *
 * 设计原则：
 *  - 设备端零改动：不改师兄的程序，后端兼容多种字段名与单位；
 *  - 只写不读：不改变原有 location_records 落库与 WebSocket 广播行为；
 *  - 失败不抛：解析异常只记日志，绝不影响设备上报主链路。
 */
@Service
@Slf4j
public class ArmParamsBridgeService {

    /** 关节字段名候选（数组） */
    private static final String[] JOINT_ARRAY_KEYS = {
            "joint", "joints", "jointAngles", "joint_angles", "angles", "q", "traj_joint"
    };
    /** 位姿字段名候选（数组或对象） */
    private static final String[] POSE_KEYS = {
            "pose", "tcp", "tcpPose", "tcp_pose", "traj_pose", "endPose"
    };

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    private final AtomicLong received = new AtomicLong();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();

    private volatile ObjectNode lastRaw;
    private volatile ObjectNode lastParsed;

    public ArmParamsBridgeService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * 收到一条可能含机械臂数据的上报。
     *
     * @param deviceId 设备号
     * @param payload  已经过 save() 包装的载荷（含 type/deviceId/timestamp）
     */
    public void onMessage(String deviceId, ObjectNode payload) {
        if (payload == null) {
            return;
        }
        long n = received.incrementAndGet();
        JsonNode params = pickParams(payload);
        if (params == null) {
            skipped.incrementAndGet();
            return;
        }
        if (params.isObject()) {
            lastRaw = ((ObjectNode) params).deepCopy();
        }
        if (n <= 2 || n % 200 == 0) {
            log.info("[机械臂桥接] 第 {} 条原始载荷: {}", n, params.toString());
        }

        try {
            double[] joint = extractJoint(params);
            if (joint == null) {
                skipped.incrementAndGet();
                if (n <= 2) {
                    log.warn("[机械臂桥接] 未识别到关节数组，字段: {}", fieldNames(params));
                }
                return;
            }
            joint = normalizeJoint(joint);
            double[] pose = normalizePose(extractPose(params));

            jdbc.update(
                    "INSERT INTO arm_telemetry "
                            + "(ts,j1,j2,j3,j4,j5,j6,x_mm,y_mm,z_mm,rx,ry,rz) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    LocalDateTime.now(),
                    joint[0], joint[1], joint[2], joint[3], joint[4], joint[5],
                    pose[0], pose[1], pose[2], pose[3], pose[4], pose[5]);

            written.incrementAndGet();
            lastParsed = buildParsed(deviceId, joint, pose);
            if (written.get() == 1L) {
                log.info("[机械臂桥接] 首条写入成功：deviceId={}, joint={}, pose={}",
                        deviceId, lastParsed.get("joint"), lastParsed.get("pose"));
            }
        } catch (Exception e) {
            skipped.incrementAndGet();
            log.warn("[机械臂桥接] 解析/写库失败: {}", e.getMessage());
        }
    }

    /** 调试快照：给 GET /api/arm-telemetry/debug 用 */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("received", received.get());
        m.put("written", written.get());
        m.put("skipped", skipped.get());
        m.put("lastRaw", lastRaw);
        m.put("lastParsed", lastParsed);
        return m;
    }

    // ====================== 解析工具 ======================

    private JsonNode pickParams(ObjectNode payload) {
        for (String key : new String[]{"armParams", "params", "parameters", "arm"}) {
            JsonNode node = payload.get(key);
            if (node != null && !node.isNull()) {
                return node;
            }
        }
        // 载荷本身就是机械臂数据（例如 type=armParams 且字段平铺）
        if (payload.has("joint") || payload.has("joints") || payload.has("pose")
                || payload.has("j1") || payload.has("joint1") || payload.has("traj_joint")) {
            return payload;
        }
        return null;
    }

    private double[] extractJoint(JsonNode params) {
        // ① 数组形式
        for (String key : JOINT_ARRAY_KEYS) {
            JsonNode node = params.get(key);
            double[] arr = toArray(node, 6);
            if (arr != null) {
                return arr;
            }
        }
        // ② 平铺 j1..j6 / joint1..joint6
        double[] flat = new double[6];
        int found = 0;
        for (int i = 1; i <= 6; i++) {
            JsonNode v = params.has("j" + i) ? params.get("j" + i)
                    : params.has("joint" + i) ? params.get("joint" + i) : null;
            if (v != null && v.isNumber()) {
                flat[i - 1] = v.asDouble();
                found++;
            }
        }
        return found == 6 ? flat : null;
    }

    private double[] extractPose(JsonNode params) {
        for (String key : POSE_KEYS) {
            JsonNode node = params.get(key);
            if (node == null || node.isNull()) {
                continue;
            }
            if (node.isArray()) {
                double[] arr = toArray(node, 6);
                if (arr != null) {
                    return arr;
                }
            } else if (node.isObject()) {
                double[] arr = new double[6];
                String[] names = {"x", "y", "z", "rx", "ry", "rz"};
                boolean ok = true;
                for (int i = 0; i < 6; i++) {
                    JsonNode v = node.get(names[i]);
                    if (v == null || !v.isNumber()) {
                        ok = false;
                        break;
                    }
                    arr[i] = v.asDouble();
                }
                if (ok) {
                    return arr;
                }
            }
        }
        // 平铺 x/y/z/rx/ry/rz
        String[] names = {"x", "y", "z", "rx", "ry", "rz"};
        double[] arr = new double[6];
        boolean ok = true;
        for (int i = 0; i < 6; i++) {
            JsonNode v = params.get(names[i]);
            if (v == null || !v.isNumber()) {
                ok = false;
                break;
            }
            arr[i] = v.asDouble();
        }
        return ok ? arr : null;
    }

    private double[] toArray(JsonNode node, int need) {
        if (node == null || !node.isArray() || node.size() < need) {
            return null;
        }
        double[] arr = new double[need];
        for (int i = 0; i < need; i++) {
            JsonNode v = node.get(i);
            if (v == null || !v.isNumber()) {
                return null;
            }
            arr[i] = v.asDouble();
        }
        return arr;
    }

    /** 关节角：看起来像弧度（绝对值都很小）时转成度 */
    private double[] normalizeJoint(double[] joint) {
        double max = 0;
        for (double v : joint) {
            max = Math.max(max, Math.abs(v));
        }
        if (max > 0 && max <= 6.3) {
            double[] deg = new double[6];
            for (int i = 0; i < 6; i++) {
                deg[i] = Math.toDegrees(joint[i]);
            }
            return deg;
        }
        return joint;
    }

    /** 位姿：位置像米（<10）则 ×1000 转毫米；姿态像弧度（<6.3）则转度 */
    private double[] normalizePose(double[] pose) {
        double[] out = new double[6];
        System.arraycopy(pose, 0, out, 0, 6);

        double maxPos = Math.max(Math.abs(out[0]), Math.max(Math.abs(out[1]), Math.abs(out[2])));
        if (maxPos > 0 && maxPos < 10) {
            out[0] *= 1000;
            out[1] *= 1000;
            out[2] *= 1000;
        }
        double maxRot = Math.max(Math.abs(out[3]), Math.max(Math.abs(out[4]), Math.abs(out[5])));
        if (maxRot > 0 && maxRot <= 6.3) {
            out[3] = Math.toDegrees(out[3]);
            out[4] = Math.toDegrees(out[4]);
            out[5] = Math.toDegrees(out[5]);
        }
        return out;
    }

    private ObjectNode buildParsed(String deviceId, double[] joint, double[] pose) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("deviceId", deviceId);
        var j = n.putArray("joint");
        for (double v : joint) {
            j.add(round(v, 4));
        }
        ObjectNode p = n.putObject("pose");
        p.put("x", round(pose[0], 3));
        p.put("y", round(pose[1], 3));
        p.put("z", round(pose[2], 3));
        p.put("rx", round(pose[3], 4));
        p.put("ry", round(pose[4], 4));
        p.put("rz", round(pose[5], 4));
        return n;
    }

    private double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    private String fieldNames(JsonNode node) {
        StringBuilder sb = new StringBuilder();
        node.fieldNames().forEachRemaining(k -> sb.append(k).append(' '));
        return sb.toString().trim();
    }
}
