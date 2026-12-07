package org.example.fruitpickingrobt.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GuiFrameCache 单元测试
 *
 * 重点验证「三通道按 channel 分格存储，互不覆盖」——
 * 这是《机器人云端同步字段说明》要求的语义：
 *   gui_frame 的 camera / detection / navigation 三通道独立发送、各最多约 5 帧/秒，
 *   若按「一台设备一张图」存储会互相覆盖，导致左右面板显示错图。
 */
class GuiFrameCacheTest {

    private GuiFrameCache cache;

    @BeforeEach
    void setUp() {
        cache = new GuiFrameCache();
    }

    @Test
    void threeChannelsDoNotOverwriteEachOther() {
        cache.put("car-001", GuiFrameCache.CH_CAMERA, "CAM", 1000L, 640, 480);
        cache.put("car-001", GuiFrameCache.CH_DETECTION, "DET", 1001L, 640, 480);
        cache.put("car-001", GuiFrameCache.CH_NAVIGATION, "NAV", 1002L, 640, 480);

        assertThat(cache.get("car-001", GuiFrameCache.CH_CAMERA).image()).isEqualTo("CAM");
        assertThat(cache.get("car-001", GuiFrameCache.CH_DETECTION).image()).isEqualTo("DET");
        assertThat(cache.get("car-001", GuiFrameCache.CH_NAVIGATION).image()).isEqualTo("NAV");
    }

    @Test
    void laterFrameOnlyReplacesItsOwnChannel() {
        cache.put("car-001", GuiFrameCache.CH_CAMERA, "CAM1", 1000L, 640, 480);
        cache.put("car-001", GuiFrameCache.CH_DETECTION, "DET1", 1001L, 640, 480);

        // 相机通道来了新帧，不能影响检测通道
        cache.put("car-001", GuiFrameCache.CH_CAMERA, "CAM2", 1002L, 640, 480);

        assertThat(cache.get("car-001", GuiFrameCache.CH_CAMERA).image()).isEqualTo("CAM2");
        assertThat(cache.get("car-001", GuiFrameCache.CH_DETECTION).image()).isEqualTo("DET1");
    }

    @Test
    void nullImageClearsOnlyThatChannel() {
        cache.put("car-001", GuiFrameCache.CH_CAMERA, "CAM", 1000L, 640, 480);
        cache.put("car-001", GuiFrameCache.CH_DETECTION, "DET", 1001L, 640, 480);

        // 文档：image=null 表示清空该通道
        cache.put("car-001", GuiFrameCache.CH_CAMERA, null, 1002L, 0, 0);

        assertThat(cache.get("car-001", GuiFrameCache.CH_CAMERA)).isNull();
        assertThat(cache.get("car-001", GuiFrameCache.CH_DETECTION).image()).isEqualTo("DET");
    }

    @Test
    void devicesAreIsolated() {
        cache.put("car-001", GuiFrameCache.CH_DETECTION, "A", 1000L, 640, 480);
        cache.put("car-002", GuiFrameCache.CH_DETECTION, "B", 1001L, 640, 480);

        assertThat(cache.get("car-001", GuiFrameCache.CH_DETECTION).image()).isEqualTo("A");
        assertThat(cache.get("car-002", GuiFrameCache.CH_DETECTION).image()).isEqualTo("B");
    }

    @Test
    void evictRemovesAllChannelsOfDevice() {
        cache.put("car-001", GuiFrameCache.CH_CAMERA, "CAM", 1000L, 640, 480);
        cache.put("car-001", GuiFrameCache.CH_DETECTION, "DET", 1001L, 640, 480);
        assertThat(cache.hasAnyFrame("car-001")).isTrue();

        cache.evict("car-001");

        assertThat(cache.hasAnyFrame("car-001")).isFalse();
        assertThat(cache.get("car-001", GuiFrameCache.CH_DETECTION)).isNull();
    }

    @Test
    void staleFrameIsTreatedAsAbsent() {
        cache.put("car-001", GuiFrameCache.CH_DETECTION, "DET", 1000L, 640, 480);

        // 刚写入时应该能取到
        assertThat(cache.get("car-001", GuiFrameCache.CH_DETECTION).image()).isEqualTo("DET");

        // TTL 过期后（超过 10 秒）应视为不存在，避免前端显示"僵尸图"
        // Frame.expired 由 receivedAt 与当前时间的差值决定，这里通过反射构造一个老帧
        GuiFrameCache.Frame stale = new GuiFrameCache.Frame(
                "OLD", 1000L, 640, 480, System.currentTimeMillis() - 60_000L);
        assertThat(stale.expired(System.currentTimeMillis())).isTrue();
        assertThat(new GuiFrameCache.Frame(
                "NEW", 1000L, 640, 480, System.currentTimeMillis()).expired(System.currentTimeMillis()))
                .isFalse();
    }

    @Test
    void unknownDeviceOrChannelReturnsNull() {
        assertThat(cache.get("car-999", GuiFrameCache.CH_CAMERA)).isNull();
        assertThat(cache.get("car-001", "no-such-channel")).isNull();
        assertThat(cache.hasAnyFrame("car-001")).isFalse();
    }
}
