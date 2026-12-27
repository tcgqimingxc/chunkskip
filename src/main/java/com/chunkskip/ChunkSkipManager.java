package com.chunkskip;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.slf4j.Logger;

/**
 * 核心逻辑：按玩家水平速度调整“玩家视距驱动”的区块加载。
 *
 * <p>工作方式（只涉及原版玩家视距票据，不动强加载票据）：
 * <ol>
 *   <li>速度超过 startSpeed 后，把玩家从原版 {@code PlayerTicketTracker} 的视距来源中“隐藏”，
 *       改为由本模组按计算出的半径 R 添加自己的 KEEPALIVE 票据（等级 31，可完整加载并 ticking）。</li>
 *   <li>速度越高 R 越小；到达 skipSpeed 后进入硬跳过，只保留 skipViewDistance 的 5x5 等小范围安全区。</li>
 *   <li>速度降下来后移除 KEEPALIVE 票据，并把玩家重新交给原版视距系统。</li>
 *   <li>强加载区块（/forceload、NeoForge TicketController、其他模组的票据）完全不碰，所以始终加载。</li>
 * </ol>
 *
 * <p>为什么只隐藏“玩家视距来源”：原版该来源会按服务器视距在玩家周围加载大量区块。
 * 高速时临时替换成小半径，既真正减少服务端区块生成/加载，又保留玩家脚下及附近区块。
 * 强制加载票据走的是独立的 TicketType，本模组不会移除它们。
 *
 * <p>全部逻辑都在服务端主线程执行（LevelTickEvent.Post）。
 */
public final class ChunkSkipManager {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** 本模组专用的安全区票据类型，避免与玩家票据/强加载票据冲突。 */
    public static final TicketType<ChunkPos> KEEPALIVE_TICKET =
            TicketType.create("chunkskip_keepalive", Comparator.comparingLong(ChunkPos::toLong));

    /** 原版玩家票据等级：ENTITY_TICKING（31），使安全区内区块完整加载并 ticking。 */
    private static final int KEEPALIVE_LEVEL = ChunkLevel.byStatus(FullChunkStatus.ENTITY_TICKING);

    private static final double TICK_SECONDS = 0.05D;
    private static final double SPEED_SMOOTHING = 0.35D;
    /** 减速迟滞：低于 startSpeed * 该系数才恢复正常视距。 */
    private static final double START_RESUME_FACTOR = 0.85D;
    /** 减速迟滞：低于 skipSpeed * 该系数才离开硬跳过。 */
    private static final double SKIP_RESUME_FACTOR = 0.90D;
    /** 单 tick 位移超过该值视为传送，丢弃该次采样（128 格/tick = 2560 格/秒）。 */
    private static final double TELEPORT_DISTANCE_SQR = 128.0D * 128.0D;

    /** UUID -> 玩家状态。主线程读写；读取方（ChunkMap mixin）使用 ConcurrentHashMap 更稳妥。 */
    private static final Map<UUID, PlayerState> STATES = new ConcurrentHashMap<>();
    /** 每个 ServerLevel 的安全区票据引用计数及在线玩家状态。 */
    private static final Map<ServerLevel, LevelState> LEVELS = new HashMap<>();

    /** 出现未预期异常时置 true，避免每个 tick 刷日志；此时所有状态会被恢复并清除。 */
    private static boolean disabledAfterError = false;

    private ChunkSkipManager() {
    }

    private enum Mode {
        NORMAL,
        THROTTLED,
        SKIPPING
    }

    // ---------------------------------------------------------------------
    // 被 Mixin / 事件调用的入口
    // ---------------------------------------------------------------------

    /** ChunkMapMixin 调用：返回该玩家本 tick 应使用的视距（只会缩小，不会放大）。 */
    public static int adjustViewDistance(ServerPlayer player, int vanillaViewDistance) {
        PlayerState state = STATES.get(player.getUUID());
        if (state == null || state.mode == Mode.NORMAL || state.level != player.serverLevel()) {
            return vanillaViewDistance;
        }
        int throttled = state.effectiveViewDistance;
        if (throttled < 0) {
            return vanillaViewDistance;
        }
        // 0 表示硬跳过时不向客户端保留任何视距区块（原版 ChunkTrackingView 支持 viewDistance=0，会得到空视图）。
        return Math.max(0, Math.min(vanillaViewDistance, throttled));
    }

    /** DistanceManagerMixin 调用：该玩家当前是否应被隐藏原版玩家视距来源。 */
    public static boolean isSourceSuppressed(ServerPlayer player) {
        PlayerState state = STATES.get(player.getUUID());
        return state != null && state.mode != Mode.NORMAL && state.level == player.serverLevel();
    }

    /** DistanceManagerMixin 调用：隐藏来源的 addPlayer 已添加 ticking 票据，记录实际所在区块。 */
    public static void onSuppressedSourceAdded(ServerPlayer player, DistanceManager distanceManager, ChunkPos chunkPos) {
        PlayerState state = STATES.get(player.getUUID());
        if (state != null && state.mode != Mode.NORMAL) {
            state.trackedDistanceManager = distanceManager;
            state.trackedChunk = chunkPos.toLong();
        }
    }

    /**
     * DistanceManagerMixin 调用：某玩家刚被 removePlayer 移除。
     * 如果同一区块里还有别的“被隐藏来源”的玩家，调用方需要补回 ticking 票据。
     */
    public static boolean onSourceRemoved(ServerPlayer removed, DistanceManager distanceManager, long chunkPos) {
        PlayerState removedState = STATES.get(removed.getUUID());
        if (removedState != null && removedState.trackedDistanceManager == distanceManager
                && removedState.trackedChunk == chunkPos) {
            removedState.trackedDistanceManager = null;
            removedState.trackedChunk = Long.MIN_VALUE;
        }
        for (PlayerState state : STATES.values()) {
            if (state.mode != Mode.NORMAL
                    && state.trackedDistanceManager == distanceManager
                    && state.trackedChunk == chunkPos) {
                return true;
            }
        }
        return false;
    }

    /** 服务端停止时清理静态状态，避免集成服务器重开世界时残留旧引用。 */
    public static void onServerStopped(ServerStoppedEvent event) {
        STATES.clear();
        LEVELS.clear();
        disabledAfterError = false;
    }

    /** 每个服务端世界 tick 结束后更新一次。 */
    public static void onLevelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return;
        }
        if (disabledAfterError) {
            return;
        }
        try {
            tickLevel(level);
        } catch (RuntimeException exception) {
            LOGGER.error("[ChunkSkip] Unexpected error; disabling the mod for this server session and restoring vanilla player loading.", exception);
            failSafeDisable();
        }
    }

    // ---------------------------------------------------------------------
    // 每个世界的更新
    // ---------------------------------------------------------------------

    private static void tickLevel(ServerLevel level) {
        ChunkSkipConfig.Settings settings = ChunkSkipConfig.load();
        List<ServerPlayer> online = new ArrayList<>(level.players());
        LevelState levelState = LEVELS.get(level);
        Set<UUID> present = new HashSet<>();

        for (ServerPlayer player : online) {
            UUID uuid = player.getUUID();
            present.add(uuid);

            PlayerState state = STATES.get(uuid);
            if (state != null && state.level != level) {
                // 玩家换了维度/世界：清理旧世界遗留的安全区票据，再按新世界重新开始。
                detachState(state);
                STATES.remove(uuid, state);
                state = null;
            }

            boolean vanillaTracksPlayer = vanillaTracksPlayer(level, player);
            boolean active = settings.enabled() && vanillaTracksPlayer;

            if (!active) {
                if (state != null && levelState != null) {
                    deactivatePlayer(levelState, player, state, vanillaTracksPlayer);
                    STATES.remove(uuid, state);
                    levelState.players.remove(uuid);
                }
                continue;
            }

            if (levelState == null) {
                levelState = new LevelState(level);
                LEVELS.put(level, levelState);
            }

            if (state == null) {
                state = new PlayerState(level);
                state.player = player;
                rememberPosition(state, player);
                STATES.put(uuid, state);
                levelState.players.put(uuid, state);
            } else {
                state.player = player;
                levelState.players.putIfAbsent(uuid, state);
            }

            updatePlayer(levelState, player, state, settings);
        }

        if (levelState != null) {
            // 清理已离开该世界的玩家（登出、换维度、被移除等）。
            for (UUID uuid : new ArrayList<>(levelState.players.keySet())) {
                if (!present.contains(uuid)) {
                    PlayerState state = levelState.players.get(uuid);
                    if (state != null) {
                        removeState(levelState, uuid, state);
                    }
                }
            }
            if (levelState.players.isEmpty() && levelState.keepaliveRefs.isEmpty()) {
                LEVELS.remove(level);
            }
        }
    }

    private static void updatePlayer(LevelState levelState, ServerPlayer player, PlayerState state, ChunkSkipConfig.Settings settings) {
        sampleSpeed(state, player);

        Mode previousMode = state.mode;
        Mode nextMode = nextMode(previousMode, state.speed, settings);

        int serverViewDistance = getServerViewDistance(player.serverLevel());
        int requestedViewDistance = clamp(player.requestedViewDistance(), 2, serverViewDistance);

        int radius = -1;
        if (nextMode != Mode.NORMAL) {
            radius = targetRadius(state.speed, requestedViewDistance, nextMode, settings);
            // 硬跳过允许半径为 0（完全跳过）；普通降速阶段仍至少保留 2 个区块。
            radius = clamp(radius, nextMode == Mode.SKIPPING ? 0 : 2, serverViewDistance);
        }

        if (previousMode == Mode.NORMAL && nextMode != Mode.NORMAL) {
            // 先切换状态，再 remove+add，让 addPlayer 走“隐藏玩家视距来源”的分支。
            state.mode = nextMode;
            state.effectiveViewDistance = radius;
            togglePlayerSource(levelState, player, state, true);
        } else if (previousMode != Mode.NORMAL && nextMode == Mode.NORMAL) {
            // 恢复原版：先取消隐藏，再 remove+add，重新加入玩家视距来源。
            state.mode = Mode.NORMAL;
            state.effectiveViewDistance = -1;
            clearRing(levelState, state);
            togglePlayerSource(levelState, player, state, false);
        } else if (nextMode != Mode.NORMAL) {
            state.mode = nextMode;
            state.effectiveViewDistance = radius;
        }

        if (nextMode != Mode.NORMAL) {
            updateRing(levelState, state, player.chunkPosition(), radius);
        }

        if (settings.debugLogging()) {
            boolean changed = previousMode != state.mode
                    || (state.mode != Mode.NORMAL && radius != state.lastLoggedRadius);
            if (changed) {
                state.lastLoggedRadius = state.mode == Mode.NORMAL ? -1 : radius;
                LOGGER.info("[ChunkSkip] {} speed={} blocks/s mode={} -> {} loadRadius={} requested={}",
                        player.getName().getString(), String.format("%.1f", state.speed),
                        previousMode, state.mode,
                        state.mode == Mode.NORMAL ? requestedViewDistance : radius,
                        requestedViewDistance);
            }
        }
    }

    // ---------------------------------------------------------------------
    // 速度与模式计算
    // ---------------------------------------------------------------------

    /** 记录初始位置，不产生速度采样。 */
    private static void rememberPosition(PlayerState state, ServerPlayer player) {
        state.lastX = player.getX();
        state.lastZ = player.getZ();
        state.hasLastPosition = true;

        Entity vehicle = player.getRootVehicle();
        if (vehicle != null && vehicle != player) {
            state.lastVehicleX = vehicle.getX();
            state.lastVehicleZ = vehicle.getZ();
            state.hasLastVehicle = true;
        } else {
            state.hasLastVehicle = false;
        }
    }

    /**
     * 用玩家自身位移和根载具位移中较大的一个计算水平速度（格/秒）。
     * 取载具位移是为了兼容 Create Aeronautics / Sable 等由载具带着玩家移动的情况。
     */
    private static void sampleSpeed(PlayerState state, ServerPlayer player) {
        double raw = 0.0D;
        boolean teleport = false;

        if (state.hasLastPosition) {
            double dx = player.getX() - state.lastX;
            double dz = player.getZ() - state.lastZ;
            double distanceSqr = dx * dx + dz * dz;
            if (distanceSqr > TELEPORT_DISTANCE_SQR) {
                teleport = true;
            } else {
                raw = Math.sqrt(distanceSqr) / TICK_SECONDS;
            }
        }
        state.lastX = player.getX();
        state.lastZ = player.getZ();
        state.hasLastPosition = true;

        Entity vehicle = player.getRootVehicle();
        if (vehicle != null && vehicle != player) {
            if (state.hasLastVehicle) {
                double dx = vehicle.getX() - state.lastVehicleX;
                double dz = vehicle.getZ() - state.lastVehicleZ;
                double distanceSqr = dx * dx + dz * dz;
                if (distanceSqr > TELEPORT_DISTANCE_SQR) {
                    teleport = true;
                } else {
                    raw = Math.max(raw, Math.sqrt(distanceSqr) / TICK_SECONDS);
                }
            }
            state.lastVehicleX = vehicle.getX();
            state.lastVehicleZ = vehicle.getZ();
            state.hasLastVehicle = true;
        } else {
            state.hasLastVehicle = false;
        }

        if (teleport) {
            raw = 0.0D;
        }

        if (!state.hasSpeedSample || teleport) {
            state.speed = raw;
            state.hasSpeedSample = true;
        } else {
            state.speed += SPEED_SMOOTHING * (raw - state.speed);
        }
    }

    private static Mode nextMode(Mode current, double speed, ChunkSkipConfig.Settings settings) {
        double start = settings.startSpeed();
        double skip = settings.skipSpeed();
        return switch (current) {
            case NORMAL -> {
                if (speed > start) {
                    yield speed >= skip ? Mode.SKIPPING : Mode.THROTTLED;
                }
                yield Mode.NORMAL;
            }
            case THROTTLED -> {
                if (speed >= skip) {
                    yield Mode.SKIPPING;
                }
                yield speed < start * START_RESUME_FACTOR ? Mode.NORMAL : Mode.THROTTLED;
            }
            case SKIPPING -> {
                if (speed >= skip * SKIP_RESUME_FACTOR) {
                    yield Mode.SKIPPING;
                }
                yield speed < start * START_RESUME_FACTOR ? Mode.NORMAL : Mode.THROTTLED;
            }
        };
    }

    /**
     * 计算当前应加载/发送的区块半径。
     * THROTTLED：从客户端请求视距线性降到 minViewDistance；
     * SKIPPING：直接降到 skipViewDistance（默认 0，即完全跳过玩家视距加载）。
     */
    private static int targetRadius(double speed, int requestedViewDistance, Mode mode, ChunkSkipConfig.Settings settings) {
        if (mode == Mode.SKIPPING) {
            return Math.min(settings.skipViewDistance(), requestedViewDistance);
        }

        int requested = Math.max(2, requestedViewDistance);
        int floor = Math.min(settings.minViewDistance(), requested);
        double t = (speed - settings.startSpeed()) / (settings.skipSpeed() - settings.startSpeed());
        t = Math.max(0.0D, Math.min(1.0D, t));
        int interpolated = (int) Math.round(requested + (floor - requested) * t);
        return clamp(interpolated, floor, requested);
    }

    // ---------------------------------------------------------------------
    // 玩家视距来源的隐藏/恢复
    // ---------------------------------------------------------------------

    /**
     * 切换玩家的视距来源。调用前必须先把 state.mode 设为目标状态（非 NORMAL 表示隐藏）。
     * remove+add 会安全地重建 ticking 票据；addPlayer 由 DistanceManagerMixin 接管。
     */
    private static void togglePlayerSource(LevelState levelState, ServerPlayer player, PlayerState state, boolean suppressed) {
        DistanceManager distanceManager = levelState.distanceManager;
        SectionPos sectionPos = SectionPos.of(player);
        if (!suppressed) {
            state.trackedDistanceManager = null;
            state.trackedChunk = Long.MIN_VALUE;
        }
        distanceManager.removePlayer(sectionPos, player);
        distanceManager.addPlayer(sectionPos, player);
    }

    private static void deactivatePlayer(LevelState levelState, ServerPlayer player, PlayerState state, boolean restoreSource) {
        Mode oldMode = state.mode;
        state.mode = Mode.NORMAL;
        state.effectiveViewDistance = -1;
        clearRing(levelState, state);
        if (oldMode != Mode.NORMAL && restoreSource) {
            togglePlayerSource(levelState, player, state, false);
        } else {
            state.trackedDistanceManager = null;
            state.trackedChunk = Long.MIN_VALUE;
        }
    }

    private static void removeState(LevelState levelState, UUID uuid, PlayerState state) {
        state.mode = Mode.NORMAL;
        state.effectiveViewDistance = -1;
        clearRing(levelState, state);
        state.trackedDistanceManager = null;
        state.trackedChunk = Long.MIN_VALUE;
        levelState.players.remove(uuid);
        STATES.remove(uuid, state);
    }

    /** 玩家切到另一世界时清理旧世界中的安全区票据（旧世界 DistanceManager 已不归该玩家使用）。 */
    private static void detachState(PlayerState state) {
        LevelState oldLevelState = LEVELS.get(state.level);
        if (oldLevelState != null) {
            clearRing(oldLevelState, state);
            oldLevelState.players.remove(state.player != null ? state.player.getUUID() : null);
            if (oldLevelState.players.isEmpty() && oldLevelState.keepaliveRefs.isEmpty()) {
                LEVELS.remove(state.level);
            }
        }
        state.mode = Mode.NORMAL;
        state.effectiveViewDistance = -1;
        state.trackedDistanceManager = null;
        state.trackedChunk = Long.MIN_VALUE;
    }

    // ---------------------------------------------------------------------
    // 安全区票据维护（同区块多玩家用引用计数，避免互相误删）
    // ---------------------------------------------------------------------

    private static void updateRing(LevelState levelState, PlayerState state, ChunkPos center, int radius) {
        if (center.equals(state.ringCenter) && radius == state.ringRadius) {
            return;
        }

        LongSet desired = new LongOpenHashSet();
        // radius == 0：不保留任何安全区票据，完全依赖原版强加载/其他票据。
        if (radius > 0) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    desired.add(ChunkPos.asLong(center.x + dx, center.z + dz));
                }
            }
        }

        for (long pos : state.ringTickets) {
            if (!desired.contains(pos)) {
                levelState.releaseKeepalive(new ChunkPos(pos));
            }
        }
        for (long pos : desired) {
            if (!state.ringTickets.contains(pos)) {
                levelState.addKeepalive(new ChunkPos(pos));
            }
        }

        state.ringTickets = desired;
        state.ringCenter = center;
        state.ringRadius = radius;
    }

    private static void clearRing(LevelState levelState, PlayerState state) {
        for (long pos : state.ringTickets) {
            levelState.releaseKeepalive(new ChunkPos(pos));
        }
        state.ringTickets.clear();
        state.ringCenter = null;
        state.ringRadius = -1;
    }

    // ---------------------------------------------------------------------
    // 辅助方法与异常兜底
    // ---------------------------------------------------------------------

    private static boolean vanillaTracksPlayer(ServerLevel level, ServerPlayer player) {
        return !player.isSpectator() || level.getGameRules().getBoolean(GameRules.RULE_SPECTATORSGENERATECHUNKS);
    }

    private static int getServerViewDistance(ServerLevel level) {
        return Math.max(2, level.getServer().getPlayerList().getViewDistance());
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 异常兜底：尽量把所有被隐藏来源的在线玩家恢复为原版视距并清掉安全区票据。
     * 这样即使本模组出错，也不会让玩家永久处于“不加载区块”的状态。
     */
    private static void failSafeDisable() {
        disabledAfterError = true;
        for (Map.Entry<ServerLevel, LevelState> entry : new ArrayList<>(LEVELS.entrySet())) {
            ServerLevel level = entry.getKey();
            LevelState levelState = entry.getValue();
            for (PlayerState state : new ArrayList<>(levelState.players.values())) {
                ServerPlayer player = state.player;
                boolean wasSuppressed = state.mode != Mode.NORMAL;
                Mode oldMode = state.mode;
                state.mode = Mode.NORMAL;
                state.effectiveViewDistance = -1;
                try {
                    clearRing(levelState, state);
                    if (wasSuppressed && player != null && player.serverLevel() == level
                            && vanillaTracksPlayer(level, player)) {
                        SectionPos sectionPos = SectionPos.of(player);
                        state.trackedDistanceManager = null;
                        state.trackedChunk = Long.MIN_VALUE;
                        levelState.distanceManager.removePlayer(sectionPos, player);
                        levelState.distanceManager.addPlayer(sectionPos, player);
                    }
                } catch (RuntimeException restoreError) {
                    LOGGER.error("[ChunkSkip] Failed to restore player {} after error (previous mode {}).",
                            player != null ? player.getName().getString() : "?", oldMode, restoreError);
                }
                state.trackedDistanceManager = null;
                state.trackedChunk = Long.MIN_VALUE;
            }
            levelState.players.clear();
            levelState.keepaliveRefs.clear();
        }
        LEVELS.clear();
        STATES.clear();
    }

    // ---------------------------------------------------------------------
    // 数据结构
    // ---------------------------------------------------------------------

    private static final class LevelState {
        final ServerLevel level;
        final DistanceManager distanceManager;
        final Map<UUID, PlayerState> players = new HashMap<>();
        final Long2IntMap keepaliveRefs = new Long2IntOpenHashMap();

        LevelState(ServerLevel level) {
            this.level = level;
            this.distanceManager = level.getChunkSource().chunkMap.getDistanceManager();
        }

        void addKeepalive(ChunkPos pos) {
            long key = pos.toLong();
            int count = keepaliveRefs.get(key);
            if (count == 0) {
                distanceManager.addTicket(KEEPALIVE_TICKET, pos, KEEPALIVE_LEVEL, pos);
            }
            keepaliveRefs.put(key, count + 1);
        }

        void releaseKeepalive(ChunkPos pos) {
            long key = pos.toLong();
            int count = keepaliveRefs.get(key);
            if (count <= 1) {
                keepaliveRefs.remove(key);
                if (count == 1) {
                    distanceManager.removeTicket(KEEPALIVE_TICKET, pos, KEEPALIVE_LEVEL, pos);
                }
            } else {
                keepaliveRefs.put(key, count - 1);
            }
        }
    }

    private static final class PlayerState {
        final ServerLevel level;
        ServerPlayer player;

        Mode mode = Mode.NORMAL;
        int effectiveViewDistance = -1;
        int lastLoggedRadius = -1;

        double speed = 0.0D;
        boolean hasSpeedSample = false;
        boolean hasLastPosition = false;
        double lastX;
        double lastZ;
        boolean hasLastVehicle = false;
        double lastVehicleX;
        double lastVehicleZ;

        /** 隐藏视距来源时，ticking 票据实际登记在哪个 DistanceManager 的哪个区块。 */
        DistanceManager trackedDistanceManager;
        long trackedChunk = Long.MIN_VALUE;

        ChunkPos ringCenter;
        int ringRadius = -1;
        LongSet ringTickets = new LongOpenHashSet();

        PlayerState(ServerLevel level) {
            this.level = level;
        }
    }
}