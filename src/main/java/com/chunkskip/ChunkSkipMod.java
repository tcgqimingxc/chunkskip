package com.chunkskip;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;

/**
 * 入口类：注册配置与游戏事件。
 * 本模组只包含服务端逻辑，没有客户端 Mixin；Sodium 等渲染模组不会受影响。
 */
@Mod(ChunkSkipMod.MOD_ID)
public final class ChunkSkipMod {
    public static final String MOD_ID = "chunkskip";

    public ChunkSkipMod(IEventBus modEventBus, ModContainer modContainer) {
        // 配置文件：config/chunkskip-common.toml
        modContainer.registerConfig(ModConfig.Type.COMMON, ChunkSkipConfig.SPEC);
        // 每个世界 tick 完成后更新速度/票据；服务器停止时清空静态状态。
        NeoForge.EVENT_BUS.addListener(ChunkSkipManager::onLevelTick);
        NeoForge.EVENT_BUS.addListener(ChunkSkipManager::onServerStopped);
    }
}
