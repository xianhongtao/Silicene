package xianhongtao.silicene.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
	@Inject(method = "handleMovePlayer", at = @At("TAIL"))
	private void silicene$onServerTeleport(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
		Silicene.getController().onServerTeleportOrRespawn();
	}

	@Inject(method = "handleRespawn", at = @At("TAIL"))
	private void silicene$onRespawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
		Silicene.getController().onServerTeleportOrRespawn();
	}

	@Inject(method = "handleLogin", at = @At("TAIL"))
	private void silicene$onLogin(ClientboundLoginPacket packet, CallbackInfo ci) {
		Silicene.getController().onServerTeleportOrRespawn();
	}
}
