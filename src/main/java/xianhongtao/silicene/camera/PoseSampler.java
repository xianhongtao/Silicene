package xianhongtao.silicene.camera;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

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
	private final AtomicLong continuityEpoch = new AtomicLong(1L);
	private final TickTrajectoryBuffer trajectoryBuffer = new TickTrajectoryBuffer();

	private volatile boolean rawInputActive;

	private boolean hasAnchor;
	private float anchorYawDeg;
	private float anchorPitchDeg;
	private boolean hasLastCameraBaseAngles;
	private float lastCameraBaseYawDeg;
	private float lastCameraBasePitchDeg;
	private float rawDeltaYawDeg;
	private float rawDeltaPitchDeg;
	private float rollDeg;
	private float fovYDeg = 70.0f;
	private float aspect = 16.0f / 9.0f;
	private double posX;
	private double posY;
	private double posZ;
	private Matrix4f projMatrix;

	public void setRawInputActive(boolean active) {
		this.rawInputActive = active;
	}

	public boolean isRawInputActive() {
		return this.rawInputActive;
	}

	public long getContinuityEpoch() {
		return this.continuityEpoch.get();
	}

	public long incrementContinuityEpoch() {
		long next = this.continuityEpoch.incrementAndGet();
		this.trajectoryBuffer.reset(next);
		synchronized (this.lock) {
			this.hasLastCameraBaseAngles = false;
			this.lastCameraBaseYawDeg = 0.0f;
			this.lastCameraBasePitchDeg = 0.0f;
		}
		return next;
	}

	public void recordTickPosition(double x, double y, double z, long timestampNanos) {
		recordTickPosition(x, y, z, 0.0f, CameraEffects.NONE, timestampNanos);
	}

	public void recordTickPosition(double x, double y, double z, float fovYDeg, long timestampNanos) {
		recordTickPosition(x, y, z, fovYDeg, CameraEffects.NONE, timestampNanos);
	}

	public void recordTickPosition(
			double x, double y, double z, float fovYDeg, CameraEffects effects, long timestampNanos) {
		this.trajectoryBuffer.recordTick(x, y, z, fovYDeg, effects, timestampNanos, this.continuityEpoch.get());
	}

	/**
	 * Samples the async presentation pose at {@code nowNanos}, substituting the smoothed
	 * {@link TickTrajectoryBuffer} position, live interpolated FOV, and camera effects when at
	 * least two keyframes exist in the current epoch.
	 */
	public CameraPose samplePresentPose(long nowNanos) {
		CameraPose latest = this.latestPose.get();
		if (latest == null) {
			return null;
		}
		TickTrajectoryBuffer.Sample sample =
				this.trajectoryBuffer.sampleForAsyncConsumer(nowNanos, latest.continuityEpoch());
		if (!sample.valid()) {
			return latest;
		}
		float fovYDeg = (sample.fovYDeg() > 0.0f) ? sample.fovYDeg() : latest.fovYDeg();
		return new CameraPose(
				latest.yawDeg(),
				latest.pitchDeg(),
				latest.rollDeg(),
				fovYDeg,
				latest.aspect(),
				latest.timestampNanos(),
				latest.sequence(),
				sample.x(),
				sample.y(),
				sample.z(),
				latest.viewRotMatrix(),
				latest.projMatrix(),
				latest.continuityEpoch(),
				sample.effects());
	}

	public CameraPose samplePresentPose() {
		return samplePresentPose(System.nanoTime());
	}

	public CameraPose updateLatestPose(float yawDeg, float pitchDeg, float rollDeg, float fovYDeg, float aspect) {
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		long epoch = this.continuityEpoch.get();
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
			pose = buildPoseLocked(yawDeg, pitchDeg, now, seq, epoch);
			this.latestPose.set(pose);
		}
		return pose;
	}

	public CameraPose updateLatestAngles(float yawDeg, float pitchDeg) {
		return updateFromGameAngles(yawDeg, pitchDeg, false);
	}

	/**
	 * Updates the latest world position sampled on the MC main thread (for 6DoF translation).
	 */
	public void updateLatestPosition(double x, double y, double z) {
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		long epoch = this.continuityEpoch.get();
		synchronized (this.lock) {
			this.posX = x;
			this.posY = y;
			this.posZ = z;
			if (this.hasAnchor) {
				float targetYaw = this.anchorYawDeg + this.rawDeltaYawDeg;
				float targetPitch = clampPitch(this.anchorPitchDeg + this.rawDeltaPitchDeg);
				this.latestPose.set(buildPoseLocked(targetYaw, targetPitch, now, seq, epoch));
			}
		}
	}

	/**
	 * Records the latest un-prerotated {@code mainCamera} orientation from {@code Camera.setRotation}.
	 */
	public void recordCameraBaseAngles(float yawDeg, float pitchDeg) {
		synchronized (this.lock) {
			this.hasLastCameraBaseAngles = true;
			this.lastCameraBaseYawDeg = yawDeg;
			this.lastCameraBasePitchDeg = pitchDeg;
		}
	}

	/**
	 * Force-reanchors the pose sampler to the most recently recorded un-prerotated {@code mainCamera}
	 * orientation when available, falling back to the provided entity angles only when no camera
	 * rotation has been recorded yet in the current continuity epoch.
	 */
	public CameraPose reanchorToLastCameraBaseOrFallback(float fallbackYawDeg, float fallbackPitchDeg) {
		synchronized (this.lock) {
			float targetYaw = this.hasLastCameraBaseAngles ? this.lastCameraBaseYawDeg : fallbackYawDeg;
			float targetPitch = this.hasLastCameraBaseAngles ? this.lastCameraBasePitchDeg : fallbackPitchDeg;
			return updateFromGameAnglesLocked(targetYaw, targetPitch, true);
		}
	}

	/**
	 * Re-anchors the base game angles to the live {@code mainCamera} orientation in
	 * {@code Camera.setRotation} (before pre-rotation) while preserving only the undrained raw mouse
	 * deltas that arrived after the last count drain. This keeps decoupled free-camera mods aligned
	 * with the rendered world frame and guarantees zero permanent drift even across
	 * {@code ignoreFirstMove} drops, teleports, or frame stutters, with zero snap-back.
	 */
	public CameraPose reanchorPreservingPendingRaw(
			float gameYawDeg, float gamePitchDeg, float pendingRawYawDeg, float pendingRawPitchDeg) {
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		long epoch = this.continuityEpoch.get();
		synchronized (this.lock) {
			this.hasAnchor = true;
			this.anchorYawDeg = gameYawDeg;
			this.anchorPitchDeg = gamePitchDeg;
			this.rawDeltaYawDeg = pendingRawYawDeg;
			float targetPitch = clampPitch(gamePitchDeg + pendingRawPitchDeg);
			this.rawDeltaPitchDeg = targetPitch - gamePitchDeg;
			float targetYaw = gameYawDeg + this.rawDeltaYawDeg;
			CameraPose pose = buildPoseLocked(targetYaw, targetPitch, now, seq, epoch);
			this.latestPose.set(pose);
			return pose;
		}
	}

	/**
	 * Updates pose from the MC main thread. While Raw Input is active, small differences between
	 * the older SDL3 game angle and the live 1000Hz raw stream are ignored to prevent periodic snap-back;
	 * only explicit re-anchors (focus/grab transitions) or large teleports (>25 deg) reset the anchor.
	 */
	public CameraPose updateFromGameAngles(float yawDeg, float pitchDeg, boolean forceReanchor) {
		synchronized (this.lock) {
			return updateFromGameAnglesLocked(yawDeg, pitchDeg, forceReanchor);
		}
	}

	private CameraPose updateFromGameAnglesLocked(float yawDeg, float pitchDeg, boolean forceReanchor) {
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
		long epoch = this.continuityEpoch.get();
		this.hasAnchor = true;
		this.anchorYawDeg = yawDeg;
		this.anchorPitchDeg = pitchDeg;
		this.rawDeltaYawDeg = 0.0f;
		this.rawDeltaPitchDeg = 0.0f;
		CameraPose pose = buildPoseLocked(yawDeg, pitchDeg, now, seq, epoch);
		this.latestPose.set(pose);
		return pose;
	}

	public CameraPose addRawMouseAngleDelta(float dYawDeg, float dPitchDeg) {
		if (dYawDeg == 0.0f && dPitchDeg == 0.0f) {
			return this.latestPose.get();
		}
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		long epoch = this.continuityEpoch.get();
		synchronized (this.lock) {
			if (!this.hasAnchor) {
				return this.latestPose.get();
			}
			this.rawDeltaYawDeg += dYawDeg;
			float targetPitch = clampPitch(this.anchorPitchDeg + this.rawDeltaPitchDeg + dPitchDeg);
			this.rawDeltaPitchDeg = targetPitch - this.anchorPitchDeg;
			float targetYaw = this.anchorYawDeg + this.rawDeltaYawDeg;
			CameraPose pose = buildPoseLocked(targetYaw, targetPitch, now, seq, epoch);
			this.latestPose.set(pose);
			return pose;
		}
	}

	public void clearRawDelta() {
		long now = System.nanoTime();
		long seq = this.sequence.incrementAndGet();
		long epoch = this.continuityEpoch.get();
		synchronized (this.lock) {
			if (this.hasAnchor) {
				this.anchorYawDeg = this.anchorYawDeg + this.rawDeltaYawDeg;
				this.anchorPitchDeg = clampPitch(this.anchorPitchDeg + this.rawDeltaPitchDeg);
				this.rawDeltaYawDeg = 0.0f;
				this.rawDeltaPitchDeg = 0.0f;
				this.latestPose.set(buildPoseLocked(this.anchorYawDeg, this.anchorPitchDeg, now, seq, epoch));
			} else {
				this.rawDeltaYawDeg = 0.0f;
				this.rawDeltaPitchDeg = 0.0f;
			}
		}
	}

	public void recordWorldRenderPose(CameraPose pose) {
		this.worldRenderPose.set(pose);
		long epoch = this.continuityEpoch.get();
		synchronized (this.lock) {
			this.fovYDeg = pose.fovYDeg();
			this.aspect = pose.aspect();
			this.posX = pose.posX();
			this.posY = pose.posY();
			this.posZ = pose.posZ();
			Matrix4fc p = pose.projMatrix();
			this.projMatrix = p != null ? new Matrix4f(p) : null;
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
							latest.sequence(),
							this.posX,
							this.posY,
							this.posZ,
							null,
							this.projMatrix,
							epoch));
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
		long next = this.continuityEpoch.incrementAndGet();
		this.trajectoryBuffer.reset(next);
		synchronized (this.lock) {
			this.hasAnchor = false;
			this.anchorYawDeg = 0.0f;
			this.anchorPitchDeg = 0.0f;
			this.hasLastCameraBaseAngles = false;
			this.lastCameraBaseYawDeg = 0.0f;
			this.lastCameraBasePitchDeg = 0.0f;
			this.rawDeltaYawDeg = 0.0f;
			this.rawDeltaPitchDeg = 0.0f;
			this.posX = 0.0;
			this.posY = 0.0;
			this.posZ = 0.0;
			this.projMatrix = null;
			this.latestPose.set(null);
		}
	}

	private CameraPose buildPoseLocked(float yawDeg, float pitchDeg, long now, long seq, long epoch) {
		return new CameraPose(
				yawDeg,
				pitchDeg,
				this.rollDeg,
				this.fovYDeg,
				this.aspect,
				now,
				seq,
				this.posX,
				this.posY,
				this.posZ,
				null,
				this.projMatrix,
				epoch);
	}

	private static float clampPitch(float pitchDeg) {
		return Math.max(MIN_PITCH_DEG, Math.min(MAX_PITCH_DEG, pitchDeg));
	}
}
