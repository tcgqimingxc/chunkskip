package com.chunkskip;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 配置文件（config/chunkskip-common.toml）。
 * 所有速度单位都是“格/秒”（水平速度），不是 km/h。
 */
public final class ChunkSkipConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    /** 速度配置允许的数值上限。 */
    private static final double MAX_SPEED = Double.MAX_VALUE;

    public static final ModConfigSpec.BooleanValue ENABLED = BUILDER
            .comment("总开关。false 时完全不干预区块加载。",
                    "Master switch. When false, chunk loading is left completely vanilla.")
            .define("enabled", true);

    public static final ModConfigSpec.DoubleValue START_SPEED = BUILDER
            .comment("开始降低视距的速度（格/秒；按 1 格=1 米即 m/s）。默认 280，相当于 1008 km/h。低于此速度保持原版行为。最大可设为 Double.MAX_VALUE。",
                    "Speed (blocks/second; treat 1 block = 1 m as m/s) at which view distance starts shrinking. Default 280 (1008 km/h). Below this, vanilla behavior is untouched. Maximum: Double.MAX_VALUE.")
            .defineInRange("startSpeed", 280.0D, 1.0D, MAX_SPEED);

    public static final ModConfigSpec.DoubleValue SKIP_SPEED = BUILDER
            .comment("进入“硬跳过”的速度（格/秒；按 1 格=1 米即 m/s）。默认 600，相当于 2160 km/h。达到后只保留 skipViewDistance 半径的区块。最大可设为 Double.MAX_VALUE。",
                    "Speed (blocks/second; treat 1 block = 1 m as m/s) at which hard-skip mode starts. Default 600 (2160 km/h). Only the skipViewDistance safety ring remains loaded. Maximum: Double.MAX_VALUE.")
            .defineInRange("skipSpeed", 600.0D, 1.0D, MAX_SPEED);

    public static final ModConfigSpec.IntValue MIN_VIEW_DISTANCE = BUILDER
            .comment("接近硬跳过速度前，普通降速阶段能降到的最小视距（区块半径，2-32）。",
                    "Lowest view distance (chunk radius, 2-32) reached by the gradual slowdown before hard-skip starts.")
            .defineInRange("minViewDistance", 4, 2, 32);

    public static final ModConfigSpec.IntValue SKIP_VIEW_DISTANCE = BUILDER
            .comment("硬跳过时保留的安全半径（区块，0-32）。0 = 完全跳过，不保留任何玩家视距区块（默认；玩家所在区块也可能不加载，请谨慎）。1 表示 3x3，2 表示 5x5。不会超过 minViewDistance。",
                    "Safety radius (chunks, 0-32) kept while hard-skipping. 0 = complete skip, no player-view chunks kept (default; even the player's own chunk may not load). 1 = 3x3, 2 = 5x5. Never exceeds minViewDistance.")
            .defineInRange("skipViewDistance", 0, 0, 32);

    public static final ModConfigSpec.BooleanValue DEBUG_LOGGING = BUILDER
            .comment("在日志中输出速度/模式/视距变化，便于排查问题。默认关闭。",
                    "Log speed/mode/view-distance changes for debugging. Off by default.")
            .define("debugLogging", false);

    public static final ModConfigSpec SPEC = BUILDER.build();

    private ChunkSkipConfig() {
    }

    /** 当前生效的配置快照；配置未加载时回退到默认值，避免启动早期报错。 */
    public static Settings load() {
        try {
            double start = START_SPEED.get();
            double skip = SKIP_SPEED.get();
            if (skip <= start) {
                // 若用户把两者设为相同/逆序，保证 skipSpeed 至少比 startSpeed 大一点；
                // startSpeed 已是 Double.MAX_VALUE 时保持两者相等（此时只会进入硬跳过或保持原版）。
                skip = start < Double.MAX_VALUE ? Math.nextUp(start) : Double.MAX_VALUE;
            }
            int minView = clamp(MIN_VIEW_DISTANCE.get(), 2, 32);
            int skipView = clamp(SKIP_VIEW_DISTANCE.get(), 0, minView);
            return new Settings(
                    ENABLED.get(),
                    start,
                    skip,
                    minView,
                    skipView,
                    DEBUG_LOGGING.get()
            );
        } catch (IllegalStateException configNotLoadedYet) {
            return Settings.DEFAULTS;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    public record Settings(
            boolean enabled,
            double startSpeed,
            double skipSpeed,
            int minViewDistance,
            int skipViewDistance,
            boolean debugLogging
    ) {
        public static final Settings DEFAULTS = new Settings(true, 280.0D, 600.0D, 4, 0, false);
    }
}