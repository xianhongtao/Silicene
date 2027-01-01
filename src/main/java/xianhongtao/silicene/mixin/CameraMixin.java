package xianhongtao.silicene.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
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
	@Final
	private Minecraft minecraft;

	@Shadow
	private Vec3 position;

	@Shadow
	private void setupPerspective(float zNear, float zFar, float fov, float width, float height) {}

	@Unique private boolean silicene$skipNextSetRotation;

	@Unique private Vec3 silicene$pivotPos;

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

	@Inject(method = "alignWithEntity", at = @At("HEAD"))
	private void silicene$beforeAlignWithEntity(float partialTick, CallbackInfo ci) {
		this.silicene$pivotPos = null;
		// In THIRD_PERSON_FRONT (mirrored), alignWithEntity calls setRotation twice: first with
		// entity angles, then with (yRot + 180, -xRot). Skip intercepting the intermediate call so
		// pre-rotation is applied exactly once to the final mirrored camera orientation.
		this.silicene$skipNextSetRotation =
				this.minecraft.options.getCameraType().isMirrored();
	}

	@Inject(
			method = "alignWithEntity",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;move(FFF)V", ordinal = 0))
	private void silicene$captureThirdPersonPivot(float partialTick, CallbackInfo ci) {
		this.silicene$pivotPos = this.position;
	}

	@Inject(method = "alignWithEntity", at = @At("RETURN"))
	private void silicene$afterAlignWithEntity(float partialTick, CallbackInfo ci) {
		this.silicene$skipNextSetRotation = false;
	}

	@Inject(method = "setRotation", at = @At("HEAD"), order = 1000)
	private void silicene$captureBaseRotation(float yRot, float xRot, CallbackInfo ci) {
		if (!this.silicene$skipNextSetRotation) {
			Silicene.getController().onCameraSetRotation((Camera) (Object) this, yRot, xRot);
		}
	}

	@ModifyVariable(method = "setRotation", at = @At("HEAD"), ordinal = 0, argsOnly = true, order = 1100)
	private float silicene$applyPreRotationYaw(float yRot) {
		if (this.silicene$skipNextSetRotation) {
			return yRot;
		}
		ReprojectionController controller = Silicene.getController();
		if (controller.shouldApplyPreRotation((Camera) (Object) this)) {
			return controller.applyPreRotationYaw(yRot);
		}
		return yRot;
	}

	@ModifyVariable(method = "setRotation", at = @At("HEAD"), ordinal = 1, argsOnly = true, order = 1100)
	private float silicene$applyPreRotationPitch(float xRot) {
		if (this.silicene$skipNextSetRotation) {
			return xRot;
		}
		ReprojectionController controller = Silicene.getController();
		if (controller.shouldApplyPreRotation((Camera) (Object) this)) {
			return controller.applyPreRotationPitch(xRot);
		}
		return xRot;
	}

	@Inject(method = "setRotation", at = @At("RETURN"))
	private void silicene$afterSetRotation(float yRot, float xRot, CallbackInfo ci) {
		this.silicene$skipNextSetRotation = false;
	}

	@Inject(method = "update", at = @At("TAIL"))
	private void silicene$onCameraUpdated(DeltaTracker deltaTracker, CallbackInfo ci) {
		Silicene.getController().onCameraUpdated((Camera) (Object) this, this.silicene$pivotPos);
	}
}
