package xianhongtao.silicene.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.player.LocalPlayer;
import org.lwjgl.sdl.SDLKeyboard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.RawMouseBridge;
import xianhongtao.silicene.camera.Win32RawMouseInput;

@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
	@Shadow
	@Final
	private Minecraft minecraft;

	@Shadow
	private boolean mouseGrabbed;

	@Shadow
	private boolean ignoreFirstMove;

	@Shadow
	private double accumulatedDX;

	@Shadow
	private double accumulatedDY;

	@Unique private final long[] silicene$rawCounts = new long[2];

	@Unique private final float[] silicene$pendingAngles = new float[2];

	@Unique private boolean silicene$dispatchingRawEvent;

	@Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
	private void silicene$suppressSdlMoveWhileRawForwarding(
			long window, double x, double y, double dx, double dy, CallbackInfo ci) {
		RawMouseBridge rawMouse = Silicene.getController().rawMouse();
		if (this.mouseGrabbed && rawMouse.isForwardingActive()) {
			if (!this.minecraft.getWindow().isFocused() || this.minecraft.gui.screen() != null) {
				return;
			}
			if ((dx != 0.0 || dy != 0.0) && rawMouse.checkAndReclaimIfStolenBySdl()) {
				return;
			}
			ci.cancel();
		}
	}

	@Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
	private void silicene$suppressSdlButtonWhileRawForwarding(
			long window, MouseButtonInfo buttonInfo, int action, CallbackInfo ci) {
		if (this.mouseGrabbed
				&& !this.silicene$dispatchingRawEvent
				&& Silicene.getController().rawMouse().isForwardingActive()) {
			ci.cancel();
		}
	}

	@Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
	private void silicene$suppressSdlScrollWhileRawForwarding(
			long window, double xOffset, double yOffset, CallbackInfo ci) {
		if (this.mouseGrabbed
				&& !this.silicene$dispatchingRawEvent
				&& Silicene.getController().rawMouse().isForwardingActive()) {
			ci.cancel();
		}
	}

	@Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
	private void silicene$drainRawMouseCounts(CallbackInfo ci) {
		RawMouseBridge rawMouse = Silicene.getController().rawMouse();
		if (this.mouseGrabbed && rawMouse.isForwardingActive()) {
			rawMouse.drainPendingCounts(this.silicene$rawCounts);
			if (this.ignoreFirstMove) {
				this.ignoreFirstMove = false;
			} else {
				long dx = this.silicene$rawCounts[0];
				long dy = this.silicene$rawCounts[1];
				if (dx != 0L || dy != 0L) {
					this.accumulatedDX += dx;
					this.accumulatedDY += dy;
				}
			}

			long windowHandle = this.minecraft.getWindow().handle();
			MouseHandler self = (MouseHandler) (Object) this;
			this.silicene$dispatchingRawEvent = true;
			try {
				Win32RawMouseInput.ButtonEvent btn;
				while ((btn = rawMouse.pollPendingButtonEvent()) != null) {
					if (!this.mouseGrabbed) {
						break;
					}
					self.onButton(
							windowHandle,
							new MouseButtonInfo(btn.button(), SDLKeyboard.SDL_GetModState()),
							btn.action());
				}
				Win32RawMouseInput.ScrollEvent scr;
				while ((scr = rawMouse.pollPendingScrollEvent()) != null) {
					if (!this.mouseGrabbed) {
						break;
					}
					self.onScroll(windowHandle, scr.deltaX(), scr.deltaY());
				}
			} finally {
				this.silicene$dispatchingRawEvent = false;
			}
		}
	}

	@Inject(method = "turnPlayer", at = @At("TAIL"))
	private void silicene$samplePoseAfterTurn(double timeDelta, CallbackInfo ci) {
		LocalPlayer player = this.minecraft.player;
		if (player != null) {
			float yaw = player.getYRot();
			float pitch = player.getXRot();
			RawMouseBridge rawMouse = Silicene.getController().rawMouse();
			if (this.mouseGrabbed && rawMouse.isForwardingActive()) {
				rawMouse.getPendingAngleDeltas(this.silicene$pendingAngles);
				Silicene.getPoseSampler()
						.reanchorPreservingPendingRaw(
								yaw, pitch, this.silicene$pendingAngles[0], this.silicene$pendingAngles[1]);
			} else {
				Silicene.getPoseSampler().updateLatestAngles(yaw, pitch);
			}
			rawMouse.onMainThreadPoseSample(yaw, pitch);
		}
	}
}
