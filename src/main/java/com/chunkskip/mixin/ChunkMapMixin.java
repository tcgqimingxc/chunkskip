package com.chunkskip.mixin;

import com.chunkskip.ChunkSkipManager;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 让原版在计算“该给玩家发送/保留多大范围的区块”时，使用本模组按速度收缩后的视距。
 * 挂点：ChunkMap#getPlayerViewDistance(ServerPlayer) 的返回值。
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Inject(method = "getPlayerViewDistance", at = @At("RETURN"), cancellable = true)
    private void chunkskip$adjustPlayerViewDistance(ServerPlayer player, CallbackInfoReturnable<Integer> cir) {
        int vanillaViewDistance = cir.getReturnValue();
        cir.setReturnValue(ChunkSkipManager.adjustViewDistance(player, vanillaViewDistance));
    }
}
