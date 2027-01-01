package xianhongtao.silicene.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.warp.OverscanController;
import xianhongtao.silicene.warp.ReprojectionController;

@Mixin(Camera.class)
public abstract class CameraMixin {
	@Shadow
	private void setupPerspective(float zNear, float zFar, float fov, float width, float height) {}

	@Redirect(
			method = "update",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;setupPerspective(FFFFF)V"))
	private void silicene$expandWorldPerspective(
			Camera instance, float zNear, float zFar, float fov, float width, float height) {
		ReprojectionController controller = Silicene.getController();
		if (controller.isOverscanActiveForCamera(instance)) {
			OverscanController.Layout layout = controller.getActiveOverscanLayout();
			float expandedFovY = OverscanController.expandVerticalFovDeg(fov, layout.scaleY());
			this.setupPerspective(zNear, zFar, expandedFovY, layout.worldWidth(), layout.worldHeight());
			return;
		}
		this.setupPerspective(zNear, zFar, fov, width, height);
	}

	@Inject(method = "calculateHudFov", at = @At("RETURN"), cancellable = true)
	private void silicene$expandFirstPersonHandFov(float partialTick, CallbackInfoReturnable<Float> cir) {
		ReprojectionController controller = Silicene.getController();
		if (controller.isOverscanActiveForCamera((Camera) (Object) this)) {
			OverscanController.Layout layout = controller.getActiveOverscanLayout();
			cir.setReturnValue(OverscanController.expandVerticalFovDeg(cir.getReturnValue(), layout.scaleY()));
		}
	}

	@Inject(method = "setRotation", at = @At("HEAD"), order = 1000)
	private void silicene$captureBaseRotation(float yRot, float xRot, CallbackInfo ci) {
		Silicene.getController().onCameraSetRotation((Camera) (Object) this, yRot, xRot);
	}

	@ModifyVariable(method = "setRotation", at = @At("HEAD"), ordinal = 0, argsOnly = true, order = 1100)
	private float silicene$applyPreRotationYaw(float yRot) {
		ReprojectionController controller = Silicene.getController();
		if (controller.shouldApplyPreRotation((Camera) (Object) this)) {
			return controller.applyPreRotationYaw(yRot);
		}
		return yRot;
	}

	@ModifyVariable(method = "setRotation", at = @At("HEAD"), ordinal = 1, argsOnly = true, order = 1100)
	private float silicene$applyPreRotationPitch(float xRot) {
		ReprojectionController controller = Silicene.getController();
		if (controller.shouldApplyPreRotation((Camera) (Object) this)) {
			return controller.applyPreRotationPitch(xRot);
		}
		return xRot;
	}

	@Inject(method = "update", at = @At("TAIL"))
	private void silicene$onCameraUpdated(DeltaTracker deltaTracker, CallbackInfo ci) {
		Silicene.getController().onCameraUpdated((Camera) (Object) this);
	}
}
