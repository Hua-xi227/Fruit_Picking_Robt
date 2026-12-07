package org.example.fruitpickingrobt.store;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GUI 三通道图像（gui_frame）最新帧缓存
 *
 * 存什么：
 *   deviceId -> channel -> { image(Base64), capturedAt, width, height }
 *   三个通道分别是：
 *     camera      GUI 相机画面（含预览）
 *     detection   检测可视化结果（画了识别框的图）
 *     navigation  黑线循迹可视化
 *
 * ★ 为什么必须按 channel 分格存（不能沿用 VideoFrameStore 的「一设备一帧」结构）：
 *   gui_frame 每条消息只带一张图 + 一个 channel 标记，三个通道各自独立发送
 *   （各最多约 5 帧/秒，到达顺序随机）。若只存一个位置，三条消息会互相覆盖：
 *   左边相机面板可能显示检测图、右边检测面板可能显示循迹图，画面还会莫名跳动。
 *
 * 为什么放内存、不放 Redis：
 *   Base64 JPEG 单帧约 30~100KB，三通道各 5 帧/秒 ≈ 1.5MB/s/设备。
 *   放 Redis 会占用大量内存且序列化开销高；而这些帧本来就是「只看最新」的临时数据，
 *   没有跨实例共享需求（同一台设备只会连到一个后端实例）。
 *   与既有 VideoFrameStore（内存 + AtomicReference）的取舍一致。
 *
 * ── 关于失败处理 ─────────────────────────────────────────────
 *   解析异常只记日志，绝不影响设备上报主链路（与 ArmParamsBridgeService 一致）。
 */
@Component
@Slf4j
public class GuiFrameCache {

    /** 通道名常量 */
    public static final String CH_CAMERA = "camera";
    public static final String CH_DETECTION = "detection";
    public static final String CH_NAVIGATION = "navigation";

    /** 帧的存活时间：超过这个时长没有新帧就视为过期（僵尸帧），读取时自动排除 */
    private static final long FRAME_TTL_MILLIS = 10_000L;

    /** 单个通道的一帧 */
    public record Frame(String image, Long capturedAt, Integer width, Integer height, long receivedAt) {
        public boolean isEmpty() {
            return image == null || image.isEmpty();
        }

        /** 是否已过期（服务端超过 TTL 没收到该通道的新帧） */
        public boolean expired(long nowMillis) {
            return nowMillis - receivedAt > FRAME_TTL_MILLIS;
        }
    }

    /** deviceId -> channel -> Frame */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Frame>> deviceFrames =
            new ConcurrentHashMap<>();

    /**
     * 收到一帧 gui_frame，按 channel 存入对应格子。
     *
     * @param deviceId 设备号
     * @param channel  通道名 camera / detection / navigation
     * @param image    Base64 字符串；null 或空串表示「清空该通道」
     * @param capturedAt 采集时间戳（设备 Unix 毫秒）
     * @param width    图像宽
     * @param height   图像高
     */
    public void put(String deviceId, String channel, String image,
                    Long capturedAt, Integer width, Integer height) {
        if (deviceId == null || deviceId.isEmpty() || channel == null || channel.isEmpty()) {
            return;
        }
        try {
            ConcurrentHashMap<String, Frame> channels =
                    deviceFrames.computeIfAbsent(deviceId, k -> new ConcurrentHashMap<>());
            if (image == null || image.isEmpty()) {
                // 文档：image=null 表示清空该通道
                channels.remove(channel);
                return;
            }
            channels.put(channel, new Frame(image, capturedAt, width, height, System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("缓存 GUI 图像帧失败: deviceId={}, channel={}, {}",
                    deviceId, channel, e.getMessage());
        }
    }

    /**
     * 读取某设备某通道的最新帧。
     *
     * <p>★ 过期帧会被自动剔除并清除 —— 这很关键：
     * 设备停止上报后（比如 GUI 关了、脚本停了），内存里不能一直留着旧图，
     * 否则前端会永远显示一张「僵尸图」（画面不动但也不消失）。
     * TTL 到期后这里返回 null，前端就会回退到其他数据源或显示占位。
     */
    public Frame get(String deviceId, String channel) {
        if (deviceId == null || channel == null) {
            return null;
        }
        Map<String, Frame> channels = deviceFrames.get(deviceId);
        if (channels == null) {
            return null;
        }
        Frame frame = channels.get(channel);
        if (frame == null) {
            return null;
        }
        if (frame.expired(System.currentTimeMillis())) {
            channels.remove(channel);
            return null;
        }
        return frame;
    }

    /** 该设备是否有任一通道的帧（用于判断 GUI 是否连着） */
    public boolean hasAnyFrame(String deviceId) {
        Map<String, Frame> channels = deviceFrames.get(deviceId);
        if (channels == null || channels.isEmpty()) {
            return false;
        }
        long now = System.currentTimeMillis();
        channels.entrySet().removeIf(e -> e.getValue().expired(now));
        return !channels.isEmpty();
    }

    /** 清理某设备的全部通道（设备断开时调用，避免内存残留） */
    public void evict(String deviceId) {
        if (deviceId != null) {
            deviceFrames.remove(deviceId);
        }
    }
}
