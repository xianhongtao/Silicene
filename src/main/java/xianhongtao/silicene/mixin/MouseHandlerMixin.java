package xianhongtao.silicene.mixin;

import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.RawMouseBridge;

@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
	@Shadow
	private boolean mouseGrabbed;

	@Shadow
	private boolean ignoreFirstMove;

	@Shadow
	private double accumulatedDX;

	@Shadow
	private double accumulatedDY;

	@Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
	private void silicene$observeConsumedMovement(CallbackInfo ci) {
		RawMouseBridge rawMouse = Silicene.getController().rawMouse();
		if (this.mouseGrabbed && rawMouse.isTrackingActive()) {
			if (this.ignoreFirstMove) {
				rawMouse.clearPendingCounts();
			} else if (this.accumulatedDX != 0.0 || this.accumulatedDY != 0.0) {
				rawMouse.onMainThreadConsumedMovement(this.accumulatedDX, this.accumulatedDY);
			}
		}
	}
}
