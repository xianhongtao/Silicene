package xianhongtao.silicene.camera;

import net.minecraft.client.Minecraft;

/**
 * Coordinates the high-frequency mouse motion sideband stream with Minecraft's MouseHandler,
 * PoseSampler, and CameraPreRotation, handling mouse sensitivity scaling and GUI/focus
 * re-anchoring without stealing Win32 Raw Input from SDL3.
 */
public final class RawMouseBridge {
	private final PoseSampler poseSampler;
	private final CameraPreRotation preRotation;
	private final SdlEventWatchMouseInput sdlWatch = new SdlEventWatchMouseInput();

	public RawMouseBridge(PoseSampler poseSampler, CameraPreRotation preRotation) {
		this.poseSampler = poseSampler;
		this.preRotation = preRotation;
	}

	public void start() {
		this.sdlWatch.start(this::onRawAngleDelta);
	}

	public void stop() {
		this.sdlWatch.setActive(false, 0.0f, 0.0f);
		this.poseSampler.setRawInputActive(false);
		this.sdlWatch.stop();
	}

	public void updateState(Minecraft mc, boolean swapchainTakenOver) {
		boolean guiOpen = mc.gui.screen() != null;
		boolean shouldPoseTrack = swapchainTakenOver
				&& this.sdlWatch.isStarted()
				&& mc.level != null
				&& mc.player != null
				&& !guiOpen
				&& mc.getWindow().isFocused()
				&& mc.mouseHandler.isMouseGrabbed()
				&& !mc.options.smoothCamera;

		if (!shouldPoseTrack) {
			if (this.sdlWatch.isActive() || this.poseSampler.isRawInputActive()) {
				this.sdlWatch.setActive(false, 0.0f, 0.0f);
				this.poseSampler.setRawInputActive(false);
				if (mc.player != null) {
					reanchorToCameraFallback(mc);
				} else {
					this.poseSampler.clearRawDelta();
				}
			}
			return;
		}

		if (!this.sdlWatch.isActive()) {
			this.sdlWatch.clearPendingGameCounts();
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
		this.sdlWatch.setActive(true, (float) (degPerCount * xSign), (float) (degPerCount * ySign));
	}

	private void reanchorToCameraFallback(Minecraft mc) {
		boolean mirrored = mc.options.getCameraType().isMirrored();
		float fallbackYaw = CameraTracker.toCameraYaw(mc.player.getYRot(), mirrored);
		float fallbackPitch = CameraTracker.toCameraPitch(mc.player.getXRot(), mirrored);
		this.poseSampler.reanchorToLastCameraBaseOrFallback(fallbackYaw, fallbackPitch);
	}

	/**
	 * Fallback angular velocity feed from main-thread SDL3 samples when high-frequency input is inactive.
	 */
	public void onMainThreadPoseSample(float yawDeg, float pitchDeg) {
		if (!this.sdlWatch.isActive()) {
			this.preRotation.recordMouseSample(yawDeg, pitchDeg, System.nanoTime());
		}
	}

	public boolean isTrackingActive() {
		return this.sdlWatch.isActive();
	}

	public void onMainThreadConsumedMovement(double dx, double dy) {
		if (this.sdlWatch.isActive()) {
			this.sdlWatch.onMainThreadConsumedMovement(dx, dy);
		}
	}

	public void getPendingAngleDeltas(float[] outYawPitch) {
		if (this.sdlWatch.isActive()) {
			this.sdlWatch.getPendingAngleDeltas(outYawPitch);
		} else {
			outYawPitch[0] = 0.0f;
			outYawPitch[1] = 0.0f;
		}
	}

	public void clearPendingCounts() {
		this.sdlWatch.clearPendingGameCounts();
	}

	private void onRawAngleDelta(float dYawDeg, float dPitchDeg) {
		CameraPose updated = this.poseSampler.addRawMouseAngleDelta(dYawDeg, dPitchDeg);
		if (updated != null) {
			this.preRotation.recordDelta(dYawDeg, dPitchDeg, updated.timestampNanos());
		}
	}
}
