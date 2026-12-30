package xianhongtao.silicene.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.state.ResetReason;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Inject(method = "extractWindow", at = @At("TAIL"))
	private void silicene$applyOverscanWindowSize(CallbackInfo ci) {
		Silicene.getController().onAfterExtractWindow((GameRenderer) (Object) this);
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
