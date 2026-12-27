package com.chunkskip.mixin;

import com.chunkskip.ChunkSkipManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.level.TickingTracker;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 接管高速玩家的“玩家视距来源”，同时保留其附近的 ticking 票据。
 *
 * <p>原版 DistanceManager#addPlayer 会做四件事：
 * 把玩家记入 playersPerChunk、更新刷怪计数、更新玩家视距票据来源、添加 ticking 票据。
 * 对于正在被限速的玩家，我们只保留 ticking 票据和区块占位，不把他加入 playersPerChunk，
 * 也不更新视距来源 —— 于是原版 PlayerTicketTracker 不会为他加载大范围区块。
 * 本模组改为只添加自己的 KEEPALIVE 安全区票据。
 *
 * <p>整个过程不读取也不修改任何强加载票据（TicketType.FORCED、NeoForge 的 neoforge:* 票据等）。
 */
@Mixin(DistanceManager.class)
public abstract class DistanceManagerMixin {
    @Shadow
    @Final
    Long2ObjectMap<ObjectSet<ServerPlayer>> playersPerChunk;

    @Shadow
    @Final
    private TickingTracker tickingTicketsTracker;

    @Shadow
    private int getPlayerTicketLevel() {
        throw new AssertionError("Mixin shadow method was not merged");
    }

    /**
     * 被限速玩家的 addPlayer：不加入玩家视距来源，只添加 ticking 票据，
     * 并留下一个空的玩家集合，保证原版 removePlayer 不会遇到 null。
     */
    @Inject(method = "addPlayer", at = @At("HEAD"), cancellable = true)
    private void chunkskip$addPlayerWithoutViewSource(SectionPos sectionPos, ServerPlayer player, CallbackInfo ci) {
        if (!ChunkSkipManager.isSourceSuppressed(player)) {
            return;
        }

        ChunkPos chunkPos = sectionPos.chunk();
        long key = chunkPos.toLong();

        // 留空集合：原版 removePlayer 会从这个集合移除玩家；空集合代表“此区块没有玩家视距来源”。
        playersPerChunk.computeIfAbsent(key, ignored -> new ObjectOpenHashSet<>());
        // 仍保留 ticking 票据，保证玩家脚下区块和载具/机器能正常 ticking。
        tickingTicketsTracker.addTicket(TicketType.PLAYER, chunkPos, getPlayerTicketLevel(), chunkPos);
        ChunkSkipManager.onSuppressedSourceAdded(player, (DistanceManager) (Object) this, chunkPos);

        ci.cancel();
    }

    /**
     * 原版 removePlayer 认为“集合空了”就会移除该区块的 ticking 票据。
     * 但被限速的玩家不在集合里；如果同一区块还有被限速玩家，需要把 ticking 票据补回来。
     */
    @Inject(method = "removePlayer", at = @At("TAIL"))
    private void chunkskip$keepTickingTicketForRemainingSuppressedPlayers(SectionPos sectionPos, ServerPlayer player, CallbackInfo ci) {
        ChunkPos chunkPos = sectionPos.chunk();
        long key = chunkPos.toLong();
        if (ChunkSkipManager.onSourceRemoved(player, (DistanceManager) (Object) this, key)) {
            playersPerChunk.computeIfAbsent(key, ignored -> new ObjectOpenHashSet<>());
            tickingTicketsTracker.addTicket(TicketType.PLAYER, chunkPos, getPlayerTicketLevel(), chunkPos);
        }
    }
}
