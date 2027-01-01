package xianhongtao.silicene.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.state.ResetReason;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Inject(method = "extractWindow", at = @At("TAIL"))
	private void silicene$applyOverscanWindowSize(CallbackInfo ci) {
		Silicene.getController().onAfterExtractWindow((GameRenderer) (Object) this);
	}

	@ModifyArg(
			method = "renderLevel",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"),
			index = 0)
	private Matrix4f silicene$captureLevelProjectionMatrix(Matrix4f projectionMatrix) {
		Silicene.getController().onLevelProjectionMatrix(projectionMatrix);
		return projectionMatrix;
	}

	@Inject(
			method = "renderLevel",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"))
	private void silicene$beforeRender3dHud(CallbackInfo ci) {
		Silicene.getController().onBeforeRender3dHud((GameRenderer) (Object) this);
	}

	@Inject(
			method = "render3dHud",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V",
							shift = At.Shift.AFTER))
	private void silicene$afterRenderItemInHand(CallbackInfo ci) {
		Silicene.getController().onAfterRenderItemInHand((GameRenderer) (Object) this);
	}

	@Inject(
			method = "render",
			at =
					@At(
							value = "INVOKE",
							target = "Lnet/minecraft/client/renderer/GameRenderer;applyPostEffects()V",
							shift = At.Shift.AFTER))
	private void silicene$afterWorldRender(CallbackInfo ci) {
		Silicene.getController().onAfterWorldRender((GameRenderer) (Object) this);
	}

	@Inject(method = "render", at = @At("TAIL"))
	private void silicene$endOfFrame(CallbackInfo ci) {
		Silicene.getController().onEndOfFrame((GameRenderer) (Object) this);
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void silicene$onClose(CallbackInfo ci) {
		Silicene.getLifecycle().requestReset(ResetReason.SHUTDOWN);
	}
}
