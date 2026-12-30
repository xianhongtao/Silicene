package xianhongtao.silicene.mixin;

import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.state.ResetReason;

@Mixin(Window.class)
public abstract class WindowMixin {
	@Inject(method = "onFramebufferResize", at = @At("HEAD"))
	private void silicene$onFramebufferResize(int width, int height, CallbackInfo ci) {
		Silicene.getLifecycle().requestReset(ResetReason.WINDOW_RESIZE);
	}

	@Inject(method = "onIconified", at = @At("HEAD"))
	private void silicene$onIconified(boolean iconified, CallbackInfo ci) {
		Silicene.getLifecycle().setWindowMinimized(iconified);
	}

	@Inject(method = "updateFullscreenState", at = @At("HEAD"))
	private void silicene$onFullscreenToggle(CallbackInfo ci) {
		Silicene.getLifecycle().requestReset(ResetReason.FULLSCREEN_TOGGLE);
	}
}
