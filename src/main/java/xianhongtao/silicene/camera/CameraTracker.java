package xianhongtao.silicene.camera;

import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.config.SiliceneConfig;
import xianhongtao.silicene.mixin.accessor.CameraAccessor;
import xianhongtao.silicene.state.ReprojectionLifecycleManager;
import xianhongtao.silicene.warp.OverscanController;

/**
 * Coordinates Minecraft camera tracking for Silicene: perspective switches, third-person orbital
 * geometry, pre-rotation offsets, 1000Hz Win32 raw mouse synchronization, 20Hz tick trajectory &
 * camera-effect sampling, and per-frame {@link CameraPose} capture.
 */
public final class CameraTracker {
	@FunctionalInterface
	public interface PreRotationSampleListener {
		void onSample(float yawDeltaDeg, float pitchDeltaDeg);
	}

	private final ReprojectionLifecycleManager lifecycle;
	private final PoseSampler poseSampler;
	private final CameraPreRotation preRotation = new CameraPreRotation();
	private final RawMouseBridge rawMouse;

	private final Matrix4f capturedLevelProjMatrix = new Matrix4f();
	private boolean hasCapturedLevelProj;
	private final float[] pendingCameraRawAngles = new float[2];
	private final double[] orbitCheckScratch = new double[3];
	private CameraType lastCameraType;

	private volatile long lastCameraUpdateNanos;
	private volatile CameraPreRotation.Offset activePreRotationOffset = CameraPreRotation.Offset.ZERO;
	private volatile PreRotationSampleListener preRotationSampleListener;

	public CameraTracker(ReprojectionLifecycleManager lifecycle, PoseSampler poseSampler) {
		this.lifecycle = lifecycle;
		this.poseSampler = poseSampler;
		this.rawMouse = new RawMouseBridge(poseSampler, this.preRotation);
	}

	public RawMouseBridge rawMouse() {
		return this.rawMouse;
	}

	public void setPreRotationSampleListener(PreRotationSampleListener listener) {
		this.preRotationSampleListener = listener;
	}

	public void startRawMouse(Minecraft mc) {
		this.rawMouse.start();
		this.rawMouse.updateState(mc, true);
	}

	public void recordMeasuredFrameAgeNanos(long ageNanos, long nowNanos) {
		this.preRotation.recordMeasuredFrameAgeNanos(ageNanos, nowNanos);
	}

	public void recordWorldFrameDurationNanos(long durationNanos) {
		this.preRotation.recordWorldFrameDurationNanos(durationNanos);
	}

	public void onBeforeRenderFrame(Minecraft mc, boolean swapchainTakenOver) {
		syncCameraTypeTransition(mc);
		this.rawMouse.updateState(mc, swapchainTakenOver);
	}

	public void onCameraSetRotation(Camera camera, float baseYaw, float basePitch) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameRenderer == null || mc.gameRenderer.mainCamera() != camera) {
			return;
		}
		syncCameraTypeTransition(mc);
		this.lastCameraUpdateNanos = System.nanoTime();
		this.poseSampler.recordCameraBaseAngles(baseYaw, basePitch);
		if (mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed() && this.rawMouse.isForwardingActive()) {
			this.rawMouse.getPendingAngleDeltas(this.pendingCameraRawAngles);
			this.poseSampler.reanchorPreservingPendingRaw(
					baseYaw, basePitch, this.pendingCameraRawAngles[0], this.pendingCameraRawAngles[1]);
		} else {
			this.poseSampler.updateLatestAngles(baseYaw, basePitch);
		}
		this.rawMouse.onMainThreadPoseSample(baseYaw, basePitch);
	}

	public boolean shouldApplyPreRotation(Camera camera) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameRenderer != null && mc.gameRenderer.mainCamera() == camera) {
			this.lastCameraUpdateNanos = System.nanoTime();
		}
		SiliceneConfig config = Silicene.getConfig();
		if (config.getPredictionStrengthPercent() <= 0) {
			return false;
		}
		return this.lifecycle.isActive()
				&& config.isEnabled()
				&& mc.level != null
				&& mc.gui.screen() == null
				&& mc.mouseHandler.isMouseGrabbed()
				&& !mc.options.smoothCamera
				&& mc.gameRenderer != null
				&& mc.gameRenderer.mainCamera() == camera;
	}

	public float applyPreRotationYaw(float rawYaw) {
		long now = System.nanoTime();
		this.lastCameraUpdateNanos = now;
		float strength = Silicene.getConfig().getPredictionStrengthPercent() / 100.0f;
		CameraPreRotation.Offset offset = this.preRotation.computeOffset(now, strength);
		this.activePreRotationOffset = offset;
		PreRotationSampleListener listener = this.preRotationSampleListener;
		if (listener != null) {
			listener.onSample(offset.yawDeltaDeg(), offset.pitchDeltaDeg());
		}
		return rawYaw + offset.yawDeltaDeg();
	}

	public float applyPreRotationPitch(float rawPitch) {
		return CameraPreRotation.clampPitch(rawPitch + this.activePreRotationOffset.pitchDeltaDeg());
	}

	public void onCameraUpdated(Camera camera, Vec3 pivotPos) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameRenderer != null && mc.gameRenderer.mainCamera() == camera && camera.isInitialized()) {
			Vec3 pos = camera.position();
			if (pivotPos != null
					&& camera.isDetached()
					&& mc.options != null
					&& !mc.options.getCameraType().isFirstPerson()) {
				float orbitDist = (float) pos.distanceTo(pivotPos);
				if (orbitDist > 1.0e-4f) {
					PoseSampler.computeOrbitCameraPosition(
							pivotPos.x,
							pivotPos.y,
							pivotPos.z,
							camera.yRot(),
							camera.xRot(),
							orbitDist,
							this.orbitCheckScratch);
					double dx = this.orbitCheckScratch[0] - pos.x;
					double dy = this.orbitCheckScratch[1] - pos.y;
					double dz = this.orbitCheckScratch[2] - pos.z;
					if ((dx * dx + dy * dy + dz * dz) < 0.01) {
						this.poseSampler.updateLatestCameraGeometry(
								pivotPos.x, pivotPos.y, pivotPos.z, pos.x, pos.y, pos.z, true, orbitDist);
						return;
					}
				}
			}
			this.poseSampler.updateLatestPosition(pos.x, pos.y, pos.z);
		}
	}

	public void onClientTick(Minecraft mc) {
		if (mc.level == null || mc.gameRenderer == null) {
			return;
		}
		syncCameraTypeTransition(mc);
		Entity camEntity = mc.getCameraEntity();
		if (camEntity == null) {
			camEntity = mc.player;
		}
		if (camEntity != null) {
			Camera camera = mc.gameRenderer.mainCamera();
			boolean useCameraEyeHeight = camera != null && camera.isInitialized() && camera.entity() == camEntity;
			double eyeX = camEntity.getX();
			double eyeY = useCameraEyeHeight
					? camEntity.getY() + ((CameraAccessor) camera).silicene$getEyeHeight()
					: camEntity.getEyePosition().y;
			double eyeZ = camEntity.getZ();
			float tickFov = (camera != null && camera.isInitialized())
					? ((CameraAccessor) camera).silicene$calculateFov(1.0f)
					: 0.0f;
			CameraEffects tickEffects = sampleTickCameraEffects(mc, camEntity);
			this.poseSampler.recordTickPosition(eyeX, eyeY, eyeZ, tickFov, tickEffects, System.nanoTime());
		}
	}

	public void onCameraEntityChanged() {
		this.poseSampler.incrementContinuityEpoch();
		this.preRotation.reset();
	}

	public void onServerTeleportOrRespawn() {
		this.poseSampler.incrementContinuityEpoch();
		this.preRotation.reset();
		this.rawMouse.clearPendingCounts();
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) {
			boolean mirrored = mc.options != null && mc.options.getCameraType().isMirrored();
			float camYaw = toCameraYaw(mc.player.getYRot(), mirrored);
			float camPitch = toCameraPitch(mc.player.getXRot(), mirrored);
			this.poseSampler.updateFromGameAngles(camYaw, camPitch, true);
			Vec3 eyePos = mc.player.getEyePosition();
			this.poseSampler.updateLatestPosition(eyePos.x, eyePos.y, eyePos.z);
		}
	}

	public void onLevelProjectionMatrix(Matrix4f projectionMatrix) {
		if (projectionMatrix != null) {
			this.capturedLevelProjMatrix.set(projectionMatrix);
			this.hasCapturedLevelProj = true;
		}
	}

	public void onEndOfFrame() {
		this.hasCapturedLevelProj = false;
	}

	public CameraPose captureRenderPose(GameRenderer renderer, OverscanController.Layout layout, long now) {
		Camera camera = renderer.mainCamera();
		CameraRenderState cameraState = renderer.gameRenderState().levelRenderState.cameraRenderState;
		float renderYaw = (cameraState != null && cameraState.initialized) ? cameraState.yRot : camera.yRot();
		float renderPitch = (cameraState != null && cameraState.initialized) ? cameraState.xRot : camera.xRot();
		float outputAspect = (float) layout.outputWidth() / (float) layout.outputHeight();
		long captureNanos = (this.lastCameraUpdateNanos > 0L && (now - this.lastCameraUpdateNanos) < 250_000_000L)
				? this.lastCameraUpdateNanos
				: now;

		Vec3 pos = (cameraState != null && cameraState.initialized && cameraState.pos != null)
				? cameraState.pos
				: camera.position();
		Matrix4f viewRot = (cameraState != null && cameraState.initialized && cameraState.viewRotationMatrix != null)
				? cameraState.viewRotationMatrix
				: camera.getViewRotationMatrix(new Matrix4f());
		Matrix4f proj = this.hasCapturedLevelProj
				? this.capturedLevelProjMatrix
				: ((cameraState != null && cameraState.initialized) ? cameraState.projectionMatrix : null);

		CameraEffects renderEffects = extractRenderCameraEffects(renderer);

		return new CameraPose(
				renderYaw,
				renderPitch,
				0.0f,
				camera.getFov(),
				outputAspect,
				captureNanos,
				0L,
				pos.x,
				pos.y,
				pos.z,
				viewRot,
				proj,
				this.poseSampler.getContinuityEpoch(),
				renderEffects);
	}

	public void stopRawMouseAndRestoreSdl() {
		this.rawMouse.stopAndRestoreSdl();
	}

	public void resetState() {
		this.lastCameraUpdateNanos = 0L;
		this.hasCapturedLevelProj = false;
		this.activePreRotationOffset = CameraPreRotation.Offset.ZERO;
		this.lastCameraType = null;
		this.poseSampler.clear();
		this.preRotation.reset();
	}

	public static float toCameraYaw(float entityYawDeg, boolean mirrored) {
		return entityYawDeg + (mirrored ? 180.0f : 0.0f);
	}

	public static float toCameraPitch(float entityPitchDeg, boolean mirrored) {
		return mirrored ? -entityPitchDeg : entityPitchDeg;
	}

	private void syncCameraTypeTransition(Minecraft mc) {
		if (mc == null || mc.options == null) {
			return;
		}
		CameraType current = mc.options.getCameraType();
		if (current == null) {
			return;
		}
		CameraType prev = this.lastCameraType;
		this.lastCameraType = current;
		if (prev != null && prev != current) {
			this.poseSampler.incrementContinuityEpoch();
			this.preRotation.reset();
			this.poseSampler.clearRawDelta();
		}
	}

	private static CameraEffects sampleTickCameraEffects(Minecraft mc, Entity camEntity) {
		boolean bobViewEnabled = Boolean.TRUE.equals(mc.options.bobView().get());
		float damageTilt = mc.options.damageTiltStrength().get().floatValue();
		float screenEffectScale = mc.options.screenEffectScale().get().floatValue();

		float walkDist = 0.0f;
		float bob = 0.0f;
		if (camEntity instanceof AbstractClientPlayer clientPlayer) {
			walkDist = clientPlayer.avatarState().getBackwardsInterpolatedWalkDistance(1.0f);
			bob = clientPlayer.avatarState().getInterpolatedBob(1.0f);
		}

		float hurtTime = 0.0f;
		int hurtDuration = 0;
		float hurtDir = 0.0f;
		boolean isDeadOrDying = false;
		float deathTime = 0.0f;
		if (camEntity instanceof LivingEntity living) {
			hurtTime = Math.max(0.0f, (float) living.hurtTime);
			hurtDuration = living.hurtDuration;
			hurtDir = living.getHurtDir();
			isDeadOrDying = living.isDeadOrDying();
			deathTime = living.deathTime;
		}

		float distortionStrength = 0.0f;
		float spinAngleDeg = 0.0f;
		LocalPlayer localPlayer = mc.player;
		if (localPlayer != null) {
			float portal = localPlayer.portalEffectIntensity;
			float nausea = localPlayer.getEffectBlendFactor(MobEffects.NAUSEA, 1.0f);
			distortionStrength = Math.max(portal, nausea) * screenEffectScale * screenEffectScale;
			spinAngleDeg = localPlayer.getSpinningEffectAngle(1.0f);
		}

		return new CameraEffects(
				bobViewEnabled,
				walkDist,
				bob,
				hurtTime,
				hurtDuration,
				hurtDir,
				damageTilt,
				isDeadOrDying,
				deathTime,
				distortionStrength,
				spinAngleDeg);
	}

	private static CameraEffects extractRenderCameraEffects(GameRenderer renderer) {
		LevelRenderState levelState = renderer.gameRenderState().levelRenderState;
		OptionsRenderState opts = renderer.gameRenderState().optionsRenderState;
		if (levelState == null || opts == null) {
			return CameraEffects.NONE;
		}
		CameraEntityRenderState ent =
				(levelState.cameraRenderState != null) ? levelState.cameraRenderState.entityRenderState : null;
		PlayerRenderState playerState = levelState.playerRenderState;

		boolean bobViewEnabled = opts.bobView && ent != null && ent.isPlayer;
		float walkDist = (ent != null) ? ent.backwardsInterpolatedWalkDistance : 0.0f;
		float bob = (ent != null) ? ent.bob : 0.0f;
		float hurtTime = (ent != null && ent.isLiving) ? Math.max(0.0f, ent.hurtTime) : 0.0f;
		int hurtDuration = (ent != null && ent.isLiving) ? ent.hurtDuration : 0;
		float hurtDir = (ent != null && ent.isLiving) ? ent.hurtDir : 0.0f;
		boolean isDeadOrDying = ent != null && ent.isLiving && ent.isDeadOrDying;
		float deathTime = (ent != null && ent.isLiving) ? ent.deathTime : 0.0f;

		float screenScale = opts.screenEffectScale;
		float distortionStrength = 0.0f;
		float spinAngleDeg = 0.0f;
		if (playerState != null) {
			distortionStrength = Math.max(playerState.portalEffectIntensity, playerState.nauseaEffectIntensity)
					* screenScale
					* screenScale;
			spinAngleDeg = playerState.spinningEffectAngle;
		}

		return new CameraEffects(
				bobViewEnabled,
				walkDist,
				bob,
				hurtTime,
				hurtDuration,
				hurtDir,
				(float) opts.damageTiltStrength,
				isDeadOrDying,
				deathTime,
				distortionStrength,
				spinAngleDeg);
	}
}
