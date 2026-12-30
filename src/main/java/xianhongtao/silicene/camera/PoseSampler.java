package xianhongtao.silicene.camera;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class PoseSampler {
	private static final float MIN_PITCH_DEG = -90.0f;
	private static final float MAX_PITCH_DEG = 90.0f;
	private static final float TELEPORT_REANCHOR_THRESHOLD_DEG = 25.0f;

	private final Object lock = new Object();
	private final AtomicReference<CameraPose> latestPose = new AtomicReference<>();
	private final AtomicReference<CameraPose> worldRenderPose = new AtomicReference<>();
	private final AtomicLong sequence = new AtomicLong();

	private volatile boolean rawInputActive;

	private boolean hasAnchor;
	private float anchorYawDeg;
	private float anchorPitchDeg;
	private float rawDeltaYawDeg;
	private float rawDeltaPitchDeg;
	private float rollDeg;
	private float fovYDeg = 70.0f;
	private float aspect = 16.0f / 9.0f;

	public void setRawInputActive(boolean active) {
		this.rawInputActive = active;
	}

	public boolean isRawInputActive() {
		return this.rawInputActive;
	}

	public CameraPose updateLatestPose(float yawDeg, float pitchDeg, float rollDeg, float fovYDeg, float aspect) {
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		CameraPose pose;
		synchronized (this.lock) {
			this.hasAnchor = true;
			this.anchorYawDeg = yawDeg;
			this.anchorPitchDeg = pitchDeg;
			this.rawDeltaYawDeg = 0.0f;
			this.rawDeltaPitchDeg = 0.0f;
			this.rollDeg = rollDeg;
			this.fovYDeg = fovYDeg;
			this.aspect = aspect;
			pose = new CameraPose(yawDeg, pitchDeg, rollDeg, fovYDeg, aspect, now, seq);
			this.latestPose.set(pose);
		}
		return pose;
	}

	public CameraPose updateLatestAngles(float yawDeg, float pitchDeg) {
		return updateFromGameAngles(yawDeg, pitchDeg, false);
	}

	/**
	 * Updates pose from the MC main thread. While Raw Input is active, small differences between
	 * the older SDL3 game angle and the live 1000Hz raw stream are ignored to prevent periodic snap-back;
	 * only explicit re-anchors (focus/grab transitions) or large teleports (>25 deg) reset the anchor.
	 */
	public CameraPose updateFromGameAngles(float yawDeg, float pitchDeg, boolean forceReanchor) {
		synchronized (this.lock) {
			if (this.rawInputActive && !forceReanchor && this.hasAnchor) {
				float currentYaw = this.anchorYawDeg + this.rawDeltaYawDeg;
				float currentPitch = this.anchorPitchDeg + this.rawDeltaPitchDeg;
				float yawDiff = Math.abs(CameraPreRotation.wrapDegrees(yawDeg - currentYaw));
				float pitchDiff = Math.abs(pitchDeg - currentPitch);
				if (yawDiff <= TELEPORT_REANCHOR_THRESHOLD_DEG && pitchDiff <= TELEPORT_REANCHOR_THRESHOLD_DEG) {
					return this.latestPose.get();
				}
			}
			long now = System.nanoTime();
			long seq = this.sequence.incrementAndGet();
			this.hasAnchor = true;
			this.anchorYawDeg = yawDeg;
			this.anchorPitchDeg = pitchDeg;
			this.rawDeltaYawDeg = 0.0f;
			this.rawDeltaPitchDeg = 0.0f;
			CameraPose pose = new CameraPose(yawDeg, pitchDeg, this.rollDeg, this.fovYDeg, this.aspect, now, seq);
			this.latestPose.set(pose);
			return pose;
		}
	}

	public CameraPose addRawMouseAngleDelta(float dYawDeg, float dPitchDeg) {
		if (dYawDeg == 0.0f && dPitchDeg == 0.0f) {
			return this.latestPose.get();
		}
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		synchronized (this.lock) {
			if (!this.hasAnchor) {
				return this.latestPose.get();
			}
			this.rawDeltaYawDeg += dYawDeg;
			float targetPitch = clampPitch(this.anchorPitchDeg + this.rawDeltaPitchDeg + dPitchDeg);
			this.rawDeltaPitchDeg = targetPitch - this.anchorPitchDeg;
			float targetYaw = this.anchorYawDeg + this.rawDeltaYawDeg;
			CameraPose pose = new CameraPose(targetYaw, targetPitch, this.rollDeg, this.fovYDeg, this.aspect, now, seq);
			this.latestPose.set(pose);
			return pose;
		}
	}

	public void clearRawDelta() {
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		synchronized (this.lock) {
			if (this.hasAnchor) {
				this.anchorYawDeg = this.anchorYawDeg + this.rawDeltaYawDeg;
				this.anchorPitchDeg = clampPitch(this.anchorPitchDeg + this.rawDeltaPitchDeg);
				this.rawDeltaYawDeg = 0.0f;
				this.rawDeltaPitchDeg = 0.0f;
				this.latestPose.set(new CameraPose(
						this.anchorYawDeg, this.anchorPitchDeg, this.rollDeg, this.fovYDeg, this.aspect, now, seq));
			} else {
				this.rawDeltaYawDeg = 0.0f;
				this.rawDeltaPitchDeg = 0.0f;
			}
		}
	}

	public void recordWorldRenderPose(CameraPose pose) {
		this.worldRenderPose.set(pose);
		synchronized (this.lock) {
			this.fovYDeg = pose.fovYDeg();
			this.aspect = pose.aspect();
			if (!this.hasAnchor) {
				this.hasAnchor = true;
				this.anchorYawDeg = pose.yawDeg();
				this.anchorPitchDeg = pose.pitchDeg();
				this.rollDeg = pose.rollDeg();
				this.rawDeltaYawDeg = 0.0f;
				this.rawDeltaPitchDeg = 0.0f;
				this.latestPose.set(pose);
			} else {
				CameraPose latest = this.latestPose.get();
				if (latest != null) {
					this.latestPose.set(new CameraPose(
							latest.yawDeg(),
							latest.pitchDeg(),
							latest.rollDeg(),
							pose.fovYDeg(),
							pose.aspect(),
							latest.timestampNanos(),
							latest.sequence()));
				}
			}
		}
	}

	public CameraPose getWorldRenderPose() {
		return this.worldRenderPose.get();
	}

	public CameraPose getLatestPose() {
		return this.latestPose.get();
	}

	public void clear() {
		this.worldRenderPose.set(null);
		synchronized (this.lock) {
			this.hasAnchor = false;
			this.anchorYawDeg = 0.0f;
			this.anchorPitchDeg = 0.0f;
			this.rawDeltaYawDeg = 0.0f;
			this.rawDeltaPitchDeg = 0.0f;
			this.latestPose.set(null);
		}
	}

	private static float clampPitch(float pitchDeg) {
		return Math.max(MIN_PITCH_DEG, Math.min(MAX_PITCH_DEG, pitchDeg));
	}
}
