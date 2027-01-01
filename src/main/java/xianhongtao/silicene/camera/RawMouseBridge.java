package xianhongtao.silicene.camera;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLMouse;

/**
 * Coordinates the 1000Hz Win32 Raw Input sideband stream with Minecraft's MouseHandler,
 * PoseSampler, and CameraPreRotation, handling mouse sensitivity scaling, GUI/focus
 * re-anchoring, and clean SDL3 relative-mode handoff on shutdown.
 */
public final class RawMouseBridge {
	private final PoseSampler poseSampler;
	private final CameraPreRotation preRotation;
	private final Win32RawMouseInput rawInput = new Win32RawMouseInput();

	public RawMouseBridge(PoseSampler poseSampler, CameraPreRotation preRotation) {
		this.poseSampler = poseSampler;
		this.preRotation = preRotation;
	}

	public void start() {
		this.rawInput.start(this::onRawAngleDelta);
	}

	public void stopAndRestoreSdl() {
		this.rawInput.setActive(false, 0.0f, 0.0f);
		this.rawInput.setForwarding(false);
		this.poseSampler.setRawInputActive(false);
		this.rawInput.stop();

		if (RenderSystem.isOnRenderThread()) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed() && mc.getWindow() != null) {
				long handle = mc.getWindow().handle();
				if (handle != 0L) {
					SDLMouse.SDL_SetWindowRelativeMouseMode(handle, false);
					SDLMouse.SDL_SetWindowRelativeMouseMode(handle, true);
				}
			}
		}
	}

	public void updateState(Minecraft mc, boolean swapchainTakenOver) {
		boolean guiOpen = mc.gui.screen() != null;
		boolean shouldForward = swapchainTakenOver
				&& this.rawInput.isStarted()
				&& mc.level != null
				&& mc.player != null
				&& !guiOpen
				&& mc.getWindow().isFocused()
				&& mc.mouseHandler.isMouseGrabbed();
		boolean shouldPoseTrack = shouldForward && !mc.options.smoothCamera;

		boolean wasForwarding = this.rawInput.isForwardingActive();
		if (!shouldForward) {
			if (wasForwarding || this.rawInput.isActive() || this.poseSampler.isRawInputActive()) {
				this.rawInput.setActive(false, 0.0f, 0.0f);
				this.rawInput.setForwarding(false);
				this.poseSampler.setRawInputActive(false);
				if (mc.player != null) {
					reanchorToCameraFallback(mc);
				} else {
					this.poseSampler.clearRawDelta();
				}
			}
			return;
		}

		if (!wasForwarding) {
			this.rawInput.clearPendingGameCounts();
			// Reclaim WM_INPUT after SDL3's grabMouse() re-registered relative mode on SDL's window.
			this.rawInput.reregisterDevice();
			this.rawInput.setForwarding(true);
		}

		if (!shouldPoseTrack) {
			if (this.rawInput.isActive() || this.poseSampler.isRawInputActive()) {
				this.rawInput.setActive(false, 0.0f, 0.0f);
				this.poseSampler.setRawInputActive(false);
				reanchorToCameraFallback(mc);
			}
			return;
		}

		if (!this.rawInput.isActive()) {
			// Anchor once from the live mainCamera base pose (falling back to player pose if not yet sampled)
			// before switching exclusively to the continuous raw stream.
			reanchorToCameraFallback(mc);
			this.poseSampler.setRawInputActive(true);
		}

		double sens = mc.options.sensitivity().get();
		double f = sens * 0.6000000238418579 + 0.20000000298023224;
		double f3 = f * f * f;
		boolean scoping = mc.options.getCameraType().isFirstPerson() && mc.player.isScoping();
		double degPerCount = (scoping ? f3 : f3 * 8.0) * 0.15;
		boolean mirrored = mc.options.getCameraType().isMirrored();
		float xSign = Boolean.TRUE.equals(mc.options.invertMouseX().get()) ? -1.0f : 1.0f;
		// In THIRD_PERSON_FRONT (mirrored), camera.xRot = -entity.xRot, so raw pitch delta sign is inverted.
		float ySign = (Boolean.TRUE.equals(mc.options.invertMouseY().get()) ? -1.0f : 1.0f) * (mirrored ? -1.0f : 1.0f);
		this.rawInput.setActive(true, (float) (degPerCount * xSign), (float) (degPerCount * ySign));
	}

	private void reanchorToCameraFallback(Minecraft mc) {
		boolean mirrored = mc.options.getCameraType().isMirrored();
		float fallbackYaw = CameraTracker.toCameraYaw(mc.player.getYRot(), mirrored);
		float fallbackPitch = CameraTracker.toCameraPitch(mc.player.getXRot(), mirrored);
		this.poseSampler.reanchorToLastCameraBaseOrFallback(fallbackYaw, fallbackPitch);
	}

	/**
	 * Fallback angular velocity feed from main-thread SDL3 samples when Raw Input is inactive.
	 */
	public void onMainThreadPoseSample(float yawDeg, float pitchDeg) {
		if (!this.rawInput.isActive()) {
			this.preRotation.recordMouseSample(yawDeg, pitchDeg, System.nanoTime());
		}
	}

	public boolean isForwardingActive() {
		return this.rawInput.isForwardingActive();
	}

	public boolean checkAndReclaimIfStolenBySdl() {
		return this.rawInput.checkAndReclaimIfStolenBySdl();
	}

	public void drainPendingCounts(long[] outDxDy) {
		this.rawInput.drainPendingGameCounts(outDxDy);
	}

	public void getPendingAngleDeltas(float[] outYawPitch) {
		if (this.rawInput.isActive()) {
			this.rawInput.getPendingAngleDeltas(outYawPitch);
		} else {
			outYawPitch[0] = 0.0f;
			outYawPitch[1] = 0.0f;
		}
	}

	public void clearPendingCounts() {
		this.rawInput.clearPendingGameCounts();
	}

	public Win32RawMouseInput.ButtonEvent pollPendingButtonEvent() {
		return this.rawInput.pollButtonEvent();
	}

	public Win32RawMouseInput.ScrollEvent pollPendingScrollEvent() {
		return this.rawInput.pollScrollEvent();
	}

	private void onRawAngleDelta(float dYawDeg, float dPitchDeg) {
		CameraPose updated = this.poseSampler.addRawMouseAngleDelta(dYawDeg, dPitchDeg);
		if (updated != null) {
			this.preRotation.recordDelta(dYawDeg, dPitchDeg, updated.timestampNanos());
		}
	}
}
