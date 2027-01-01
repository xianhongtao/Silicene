package xianhongtao.silicene.warp;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.level.CameraEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.CameraEffects;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.camera.CameraPreRotation;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.camera.RawMouseBridge;
import xianhongtao.silicene.config.SiliceneConfig;
import xianhongtao.silicene.mixin.accessor.CameraAccessor;
import xianhongtao.silicene.state.ReprojectionLifecycleManager;
import xianhongtao.silicene.state.ResetReason;
import xianhongtao.silicene.vulkan.HandMaskDilatePipeline;
import xianhongtao.silicene.vulkan.MailboxGpuPool;
import xianhongtao.silicene.vulkan.OffscreenLayerTargets;
import xianhongtao.silicene.vulkan.RenderPearlBridge;
import xianhongtao.silicene.vulkan.Reprojection6DofPipeline;

import java.util.Optional;

/**
 * Top-level render-thread orchestrator for Silicene. Bridges Minecraft's frame lifecycle with
 * overscan sizing, camera pre-rotation, world/HUD/Iris hand-mask capture, 1:1 synchronous fallback,
 * and asynchronous mailbox publishing / swapchain takeover.
 */
public final class ReprojectionController {
	private static final Vector4f TRANSPARENT_CLEAR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);
	private static final int IRIS_HAND_MASK_RADIUS = 4;
	private static final int VANILLA_HAND_MASK_RADIUS = 2;

	private final ReprojectionLifecycleManager lifecycle;
	private final PoseSampler poseSampler;
	private final CameraPreRotation cameraPreRotation = new CameraPreRotation();
	private final RawMouseBridge rawMouse;
	private final IrisCompatBridge irisCompat = new IrisCompatBridge();
	private final OffscreenLayerTargets targets = new OffscreenLayerTargets();
	private final Reprojection6DofPipeline syncPipeline = new Reprojection6DofPipeline();
	private final HandMaskDilatePipeline handMaskPipeline = new HandMaskDilatePipeline();
	private final FrameMailbox mailbox = new FrameMailbox();
	private final MailboxGpuPool mailboxPool = new MailboxGpuPool();
	private final AsyncReprojectionThread asyncThread;

	private boolean worldCapturedThisFrame;
	private boolean hudDrawnThisFrame;
	private boolean handMaskReadyThisFrame;
	private boolean depthReadyThisFrame;
	private boolean vanillaPreHandDepthCaptured;
	private boolean syncOverscanBlitReady;
	private boolean loggedInitFailure;

	private final Matrix4f capturedLevelProjMatrix = new Matrix4f();
	private boolean hasCapturedLevelProj;
	private final float[] pendingCameraRawAngles = new float[2];
	private final double[] orbitCheckScratch = new double[3];
	private CameraType lastCameraType;

	private int activeAsyncWriteSlot = -1;
	private int pendingPublishSlot = -1;
	private CameraPose pendingPublishPose;
	private OverscanController.Layout pendingPublishLayout = OverscanController.Layout.identity(0, 0);
	private OverscanController.Layout capturedWorldLayout = OverscanController.Layout.identity(0, 0);
	private boolean pendingPublishHasHud;
	private boolean pendingPublishHasHandMask;
	private boolean pendingPublishHasDepth;
	private boolean pendingTakeover;

	private volatile boolean swapchainTakenOver;
	private volatile long lastWorldCaptureNanos;
	private volatile long lastCameraUpdateNanos;
	private volatile boolean lastInterpolationSetting = true;
	private volatile int lastHorizontalOverscanPercent;
	private volatile int lastVerticalOverscanPercent;
	private volatile OverscanController.Layout activeOverscanLayout = OverscanController.Layout.identity(0, 0);
	private volatile CameraPreRotation.Offset activePreRotationOffset = CameraPreRotation.Offset.ZERO;

	public ReprojectionController(ReprojectionLifecycleManager lifecycle, PoseSampler poseSampler) {
		this.lifecycle = lifecycle;
		this.poseSampler = poseSampler;
		this.rawMouse = new RawMouseBridge(poseSampler, this.cameraPreRotation);
		this.asyncThread = new AsyncReprojectionThread(lifecycle, poseSampler, this.mailbox, this.mailboxPool);
		this.asyncThread.setFrameAgeListener(
				ageNanos -> this.cameraPreRotation.recordMeasuredFrameAgeNanos(ageNanos, System.nanoTime()));
	}

	public RawMouseBridge rawMouse() {
		return this.rawMouse;
	}

	public boolean isSwapchainTakenOver() {
		return this.swapchainTakenOver && this.asyncThread.isRunning();
	}

	public void recordMidFrameSplits(int splitCount) {
		this.asyncThread.recordMidFrameSplits(splitCount);
	}

	// ---- Camera pre-rotation & overscan hooks ----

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
		CameraPreRotation.Offset offset = this.cameraPreRotation.computeOffset(now, strength);
		this.activePreRotationOffset = offset;
		this.asyncThread.recordPreRotationSample(offset.yawDeltaDeg(), offset.pitchDeltaDeg());
		return rawYaw + offset.yawDeltaDeg();
	}

	public float applyPreRotationPitch(float rawPitch) {
		return CameraPreRotation.clampPitch(rawPitch + this.activePreRotationOffset.pitchDeltaDeg());
	}

	public boolean isOverscanActiveForCamera(Camera camera) {
		Minecraft mc = Minecraft.getInstance();
		return this.activeOverscanLayout.active() && mc.gameRenderer != null && mc.gameRenderer.mainCamera() == camera;
	}

	public OverscanController.Layout getActiveOverscanLayout() {
		return this.activeOverscanLayout;
	}

	public GpuTextureView resolveSyncBlitTextureView(GpuTextureView original) {
		if (this.syncOverscanBlitReady && this.targets.isInitialized() && this.targets.syncPresentTarget() != null) {
			GpuTextureView view = this.targets.syncPresentTarget().getColorTextureView();
			if (view != null) {
				return view;
			}
		}
		return original;
	}

	public void onConfigChanged(SiliceneConfig config) {
		boolean interp = config.isReprojectionInterpolation();
		int hPct = config.getHorizontalOverscanPercent();
		int vPct = config.getVerticalOverscanPercent();
		if (!config.isEnabled()
				|| interp != this.lastInterpolationSetting
				|| hPct != this.lastHorizontalOverscanPercent
				|| vPct != this.lastVerticalOverscanPercent) {
			this.lastInterpolationSetting = interp;
			this.lastHorizontalOverscanPercent = hPct;
			this.lastVerticalOverscanPercent = vPct;
			this.lifecycle.requestReset(ResetReason.CONFIG_DISABLED);
		}
	}

	// ---- Per-frame Minecraft render hooks ----

	/**
	 * Wait-free main-thread pre-frame hook: NEVER cancels renderFrame and NEVER sleeps.
	 */
	public void onBeforeRenderFrame(Minecraft mc) {
		syncCameraTypeTransition(mc);
		this.asyncThread.setGuiOpen(mc.gui.screen() != null);
		this.rawMouse.updateState(mc, isSwapchainTakenOver());
		if (mc.getWindow() != null) {
			refreshOverscanLayout(mc.getWindow().getWidth(), mc.getWindow().getHeight(), mc);
		}
		if (isSwapchainTakenOver()) {
			this.asyncThread.setOutputTarget(resolveOutputTarget(mc, Silicene.getConfig()));
		}
	}

	public void onAfterExtractWindow(GameRenderer renderer) {
		WindowRenderState windowState = renderer.gameRenderState().windowRenderState;
		refreshOverscanLayout(windowState.width, windowState.height, Minecraft.getInstance());
		OverscanController.Layout layout = this.activeOverscanLayout;
		if (layout.active()) {
			windowState.width = layout.worldWidth();
			windowState.height = layout.worldHeight();
		}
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
			Vec3 eyePos = camEntity.getEyePosition();
			Camera camera = mc.gameRenderer.mainCamera();
			float tickFov = (camera != null && camera.isInitialized())
					? ((CameraAccessor) camera).silicene$calculateFov(1.0f)
					: 0.0f;
			CameraEffects tickEffects = sampleTickCameraEffects(mc, camEntity);
			this.poseSampler.recordTickPosition(eyePos.x, eyePos.y, eyePos.z, tickFov, tickEffects, System.nanoTime());
		}
	}

	public void onCameraEntityChanged() {
		this.poseSampler.incrementContinuityEpoch();
		this.cameraPreRotation.reset();
	}

	public void onServerTeleportOrRespawn() {
		this.poseSampler.incrementContinuityEpoch();
		this.cameraPreRotation.reset();
		this.rawMouse.clearPendingCounts();
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) {
			boolean mirrored = mc.options != null && mc.options.getCameraType().isMirrored();
			float camYaw = mc.player.getYRot() + (mirrored ? 180.0f : 0.0f);
			float camPitch = mirrored ? -mc.player.getXRot() : mc.player.getXRot();
			this.poseSampler.updateFromGameAngles(camYaw, camPitch, true);
			Vec3 eyePos = mc.player.getEyePosition();
			this.poseSampler.updateLatestPosition(eyePos.x, eyePos.y, eyePos.z);
		}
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
			this.cameraPreRotation.reset();
			this.poseSampler.clearRawDelta();
		}
	}

	public void onLevelProjectionMatrix(Matrix4f projectionMatrix) {
		if (projectionMatrix != null) {
			this.capturedLevelProjMatrix.set(projectionMatrix);
			this.hasCapturedLevelProj = true;
		}
	}

	public void onBeforeRender3dHud(GameRenderer renderer) {
		this.vanillaPreHandDepthCaptured = false;
		this.depthReadyThisFrame = false;
		this.handMaskReadyThisFrame = false;

		Minecraft mc = Minecraft.getInstance();
		SiliceneConfig config = Silicene.getConfig();
		if (mc.level == null
				|| !this.lifecycle.isActive()
				|| !config.isEnabled()
				|| this.irisCompat.isShaderPackInUse()) {
			return;
		}

		RenderTarget mainTarget = renderer.mainRenderTarget();
		if (mainTarget == null
				|| !mainTarget.hasDepth()
				|| mainTarget.getDepthTextureView() == null
				|| mainTarget.width <= 0
				|| mainTarget.height <= 0) {
			return;
		}

		Optional<VulkanDevice> optDevice = RenderPearlBridge.getVulkanDevice();
		if (optDevice.isEmpty()) {
			return;
		}
		VulkanDevice device = optDevice.get();
		CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
		Optional<VulkanCommandEncoder> optVkEncoder = RenderPearlBridge.getVulkanCommandEncoder(encoder);
		if (optVkEncoder.isEmpty()) {
			return;
		}
		VulkanCommandEncoder vkEncoder = optVkEncoder.get();

		OverscanController.Layout frameLayout = resolveFrameLayout(mainTarget);
		boolean wantAsync =
				config.isReprojectionInterpolation() && RenderPearlBridge.isSupportedAsyncSurface(mc.windowSurface());
		if (!ensureGpuResources(device, vkEncoder, frameLayout, wantAsync) || !this.handMaskPipeline.isInitialized()) {
			return;
		}

		long mainDepthView = RenderPearlBridge.getVkImageView(mainTarget.getDepthTextureView());
		if (mainDepthView == 0L) {
			return;
		}

		VkCommandBuffer cmdBuf = vkEncoder.allocateAndBeginTransientCommandBuffer();
		this.handMaskPipeline.recordDispatch(
				device,
				cmdBuf,
				mainDepthView,
				mainDepthView,
				this.targets.worldDepthVkImageView(),
				this.targets.handMaskVkImageView(),
				mainTarget.width,
				mainTarget.height,
				0,
				HandMaskDilatePipeline.MODE_VANILLA_DEPTH_ONLY);
		VK10.vkEndCommandBuffer(cmdBuf);
		vkEncoder.execute(cmdBuf);
		this.vanillaPreHandDepthCaptured = true;
	}

	public void onAfterRenderItemInHand(GameRenderer renderer) {
		if (!this.vanillaPreHandDepthCaptured
				|| this.irisCompat.isShaderPackInUse()
				|| !this.handMaskPipeline.isInitialized()
				|| !this.targets.isInitialized()) {
			return;
		}

		RenderTarget mainTarget = renderer.mainRenderTarget();
		if (mainTarget == null || !mainTarget.hasDepth() || mainTarget.getDepthTextureView() == null) {
			return;
		}
		long postHandDepthView = RenderPearlBridge.getVkImageView(mainTarget.getDepthTextureView());
		if (postHandDepthView == 0L) {
			return;
		}

		Optional<VulkanDevice> optDevice = RenderPearlBridge.getVulkanDevice();
		CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
		Optional<VulkanCommandEncoder> optVkEncoder = RenderPearlBridge.getVulkanCommandEncoder(encoder);
		if (optDevice.isEmpty() || optVkEncoder.isEmpty()) {
			return;
		}

		VulkanDevice device = optDevice.get();
		VulkanCommandEncoder vkEncoder = optVkEncoder.get();
		VkCommandBuffer cmdBuf = vkEncoder.allocateAndBeginTransientCommandBuffer();
		this.handMaskPipeline.recordDispatch(
				device,
				cmdBuf,
				this.targets.worldDepthVkImageView(),
				postHandDepthView,
				this.targets.worldDepthVkImageView(),
				this.targets.handMaskVkImageView(),
				mainTarget.width,
				mainTarget.height,
				VANILLA_HAND_MASK_RADIUS,
				HandMaskDilatePipeline.MODE_VANILLA_MASK);
		VK10.vkEndCommandBuffer(cmdBuf);
		vkEncoder.execute(cmdBuf);
		this.depthReadyThisFrame = true;
		this.handMaskReadyThisFrame = true;
	}

	public void onAfterWorldRender(GameRenderer renderer) {
		restoreWindowRenderState(renderer);

		this.worldCapturedThisFrame = false;
		this.hudDrawnThisFrame = false;
		this.syncOverscanBlitReady = false;
		abortActiveAsyncWriteSlot();

		if (this.irisCompat.pollShaderReloaded()) {
			this.lifecycle.requestReset(ResetReason.SHADER_RELOAD);
			return;
		}

		Optional<VulkanDevice> optDevice = RenderPearlBridge.getVulkanDevice();
		this.lifecycle.setVulkanBackendAvailable(optDevice.isPresent());
		if (optDevice.isEmpty()) {
			return;
		}

		Minecraft mc = Minecraft.getInstance();
		SiliceneConfig config = Silicene.getConfig();
		if (mc.level == null || !this.lifecycle.isActive() || !config.isEnabled()) {
			return;
		}

		long now = System.nanoTime();
		if (this.lastWorldCaptureNanos > 0L) {
			this.cameraPreRotation.recordWorldFrameDurationNanos(now - this.lastWorldCaptureNanos);
		}
		this.lastWorldCaptureNanos = now;

		RenderTarget mainTarget = renderer.mainRenderTarget();
		if (mainTarget == null
				|| mainTarget.getColorTexture() == null
				|| mainTarget.width <= 0
				|| mainTarget.height <= 0) {
			return;
		}

		OverscanController.Layout frameLayout = resolveFrameLayout(mainTarget);
		this.capturedWorldLayout = frameLayout;

		VulkanDevice device = optDevice.get();
		CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
		Optional<VulkanCommandEncoder> optVkEncoder = RenderPearlBridge.getVulkanCommandEncoder(encoder);
		if (optVkEncoder.isEmpty()) {
			return;
		}
		VulkanCommandEncoder vkEncoder = optVkEncoder.get();

		boolean wantAsync =
				config.isReprojectionInterpolation() && RenderPearlBridge.isSupportedAsyncSurface(mc.windowSurface());
		if (!ensureGpuResources(device, vkEncoder, frameLayout, wantAsync)) {
			return;
		}

		CameraPose renderPose = captureRenderPose(renderer, frameLayout, now);
		this.poseSampler.recordWorldRenderPose(renderPose);
		if (mc.gui.screen() != null) {
			this.poseSampler.updateFromGameAngles(renderPose.yawDeg(), renderPose.pitchDeg(), true);
		}

		boolean copiedToMailbox = wantAsync && tryCopyWorldToMailbox(device, vkEncoder, mainTarget);
		if (!copiedToMailbox) {
			encoder.copyTextureToTexture(
					mainTarget.getColorTexture(),
					this.targets.worldCopyTarget().getColorTexture(),
					0,
					0,
					0,
					0,
					0,
					mainTarget.width,
					mainTarget.height);
		}
		encoder.clearColorTexture(this.targets.hudTarget().getColorTexture(), TRANSPARENT_CLEAR);
		if (this.irisCompat.isShaderPackInUse()) {
			captureIrisDepthAndMask(device, vkEncoder, mainTarget.width, mainTarget.height);
		} else if (!this.depthReadyThisFrame) {
			captureVanillaDepthNoHandFallback(device, vkEncoder, mainTarget);
		}

		this.worldCapturedThisFrame = true;
		this.asyncThread.recordWorldFrameSubmitted();
	}

	public RenderTarget getGuiRenderTarget(RenderTarget original) {
		if (this.worldCapturedThisFrame && this.lifecycle.isActive() && this.targets.isInitialized()) {
			this.hudDrawnThisFrame = true;
			return this.targets.hudTarget();
		}
		return original;
	}

	public void onEndOfFrame(GameRenderer renderer) {
		restoreWindowRenderState(renderer);

		Minecraft mc = Minecraft.getInstance();
		SiliceneConfig config = Silicene.getConfig();
		this.lastInterpolationSetting = config.isReprojectionInterpolation();
		this.lastHorizontalOverscanPercent = config.getHorizontalOverscanPercent();
		this.lastVerticalOverscanPercent = config.getVerticalOverscanPercent();

		if (this.worldCapturedThisFrame
				&& this.lifecycle.isActive()
				&& this.targets.isInitialized()
				&& this.syncPipeline.isInitialized()) {
			Optional<VulkanDevice> optDevice = RenderPearlBridge.getVulkanDevice();
			CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
			Optional<VulkanCommandEncoder> optVkEncoder = RenderPearlBridge.getVulkanCommandEncoder(encoder);
			CameraPose renderPose = this.poseSampler.getWorldRenderPose();

			boolean useAsync = config.isReprojectionInterpolation()
					&& RenderPearlBridge.isSupportedAsyncSurface(mc.windowSurface())
					&& this.mailboxPool.isInitialized();

			if (useAsync
					&& this.activeAsyncWriteSlot >= 0
					&& optDevice.isPresent()
					&& optVkEncoder.isPresent()
					&& renderPose != null) {
				prepareAsyncPublish(mc, config, optVkEncoder.get(), renderPose);
			} else if (!useAsync) {
				abortActiveAsyncWriteSlot();
				if (optDevice.isPresent() && optVkEncoder.isPresent() && renderPose != null) {
					dispatchSyncFallback(
							mc, optDevice.get(), optVkEncoder.get(), renderer.mainRenderTarget(), renderPose);
				}
			} else {
				abortActiveAsyncWriteSlot();
			}
		} else {
			abortActiveAsyncWriteSlot();
		}

		this.worldCapturedThisFrame = false;
		this.hudDrawnThisFrame = false;
		this.handMaskReadyThisFrame = false;
		this.depthReadyThisFrame = false;
		this.vanillaPreHandDepthCaptured = false;
		this.hasCapturedLevelProj = false;
		this.lifecycle.onFrameCompleted(config.isEnabled(), mc.level != null);
	}

	public void onAfterEncoderSubmit() {
		if (this.pendingPublishSlot < 0) {
			return;
		}
		int slotIdx = this.pendingPublishSlot;
		this.pendingPublishSlot = -1;

		long targetValue = 0L;
		CommandEncoder encoder = RenderSystem.tryGetDevice() != null
				? RenderSystem.tryGetDevice().createCommandEncoder()
				: null;
		Optional<VulkanCommandEncoder> optVkEncoder =
				encoder != null ? RenderPearlBridge.getVulkanCommandEncoder(encoder) : Optional.empty();
		if (optVkEncoder.isPresent()) {
			targetValue = Math.max(0L, RenderPearlBridge.getCurrentSubmitIndex(optVkEncoder.get()) - 1L);
		}

		OverscanController.Layout layout = this.pendingPublishLayout;
		this.mailbox.publishSlot(
				slotIdx,
				this.pendingPublishPose,
				targetValue,
				layout.outputWidth(),
				layout.outputHeight(),
				layout.worldWidth(),
				layout.worldHeight(),
				layout.cropOffsetX(),
				layout.cropOffsetY(),
				layout.scaleX(),
				layout.scaleY(),
				this.pendingPublishHasHud,
				false,
				this.pendingPublishHasHandMask,
				this.pendingPublishHasDepth);
		this.pendingPublishPose = null;
	}

	public void onAfterPresent(Minecraft mc) {
		if (!this.pendingTakeover) {
			return;
		}
		this.pendingTakeover = false;

		if (!this.lifecycle.isActive()
				|| !Silicene.getConfig().isEnabled()
				|| !Silicene.getConfig().isReprojectionInterpolation()) {
			return;
		}

		Optional<VulkanDevice> optDevice = RenderPearlBridge.getVulkanDevice();
		Optional<D3D12GpuSurface> optDxgiSurface = RenderPearlBridge.getD3D12Surface(mc.windowSurface());
		Optional<VulkanGpuSurface> optVkSurface = RenderPearlBridge.getVulkanSurface(mc.windowSurface());
		CommandEncoder encoder = RenderSystem.tryGetDevice() != null
				? RenderSystem.tryGetDevice().createCommandEncoder()
				: null;
		Optional<VulkanCommandEncoder> optVkEncoder =
				encoder != null ? RenderPearlBridge.getVulkanCommandEncoder(encoder) : Optional.empty();
		if (optDevice.isEmpty() || optVkEncoder.isEmpty() || (optDxgiSurface.isEmpty() && optVkSurface.isEmpty())) {
			return;
		}

		long timelineSem = RenderPearlBridge.getTimelineSemaphore(optVkEncoder.get());
		if (timelineSem == 0L) {
			return;
		}

		if (optDxgiSurface.isPresent()) {
			this.asyncThread.startOrResumeDxgi(optDevice.get(), optDxgiSurface.get(), timelineSem);
		} else {
			this.asyncThread.startOrResume(optDevice.get(), optVkSurface.get(), timelineSem);
		}
		this.rawMouse.start();
		this.swapchainTakenOver = true;
		this.asyncThread.setGuiOpen(mc.gui.screen() != null);
		this.rawMouse.updateState(mc, true);
	}

	public void drainAndDestroy() {
		this.swapchainTakenOver = false;
		this.pendingTakeover = false;
		this.rawMouse.stopAndRestoreSdl();

		abortActiveAsyncWriteSlot();
		if (this.pendingPublishSlot >= 0) {
			this.mailbox.abortWriteSlot(this.pendingPublishSlot);
			this.pendingPublishSlot = -1;
		}
		this.pendingPublishPose = null;
		this.lastWorldCaptureNanos = 0L;
		this.lastCameraUpdateNanos = 0L;
		this.worldCapturedThisFrame = false;
		this.hudDrawnThisFrame = false;
		this.handMaskReadyThisFrame = false;
		this.depthReadyThisFrame = false;
		this.vanillaPreHandDepthCaptured = false;
		this.hasCapturedLevelProj = false;
		this.syncOverscanBlitReady = false;
		this.activeOverscanLayout = OverscanController.Layout.identity(0, 0);
		this.capturedWorldLayout = OverscanController.Layout.identity(0, 0);
		this.activePreRotationOffset = CameraPreRotation.Offset.ZERO;
		this.lastCameraType = null;

		VulkanDevice device = RenderPearlBridge.getVulkanDevice().orElse(null);
		this.asyncThread.stopAndDestroy(device);
		if (device != null) {
			VK10.vkDeviceWaitIdle(device.vkDevice());
		}
		this.mailboxPool.destroy(device, this.mailbox);
		this.mailbox.resetAll();
		this.handMaskPipeline.destroy(device);
		this.syncPipeline.destroy(device);
		if (RenderSystem.isOnRenderThread()) {
			this.targets.destroy(device);
		}
		this.poseSampler.clear();
		this.cameraPreRotation.reset();
	}

	// ---- Private helpers ----

	private void refreshOverscanLayout(int outW, int outH, Minecraft mc) {
		SiliceneConfig config = Silicene.getConfig();
		boolean wantOverscan = this.lifecycle.isActive()
				&& config.isEnabled()
				&& mc.level != null
				&& (config.getHorizontalOverscanPercent() > 0 || config.getVerticalOverscanPercent() > 0);
		if (!wantOverscan || outW <= 0 || outH <= 0) {
			this.activeOverscanLayout = OverscanController.Layout.identity(outW, outH);
			return;
		}
		GpuDevice gpu = RenderSystem.tryGetDevice();
		int maxTex = gpu != null ? gpu.getDeviceInfo().limits().maxTextureSize() : 16384;
		this.activeOverscanLayout = OverscanController.compute(
				outW, outH, config.getHorizontalOverscanPercent(), config.getVerticalOverscanPercent(), maxTex);
	}

	private void restoreWindowRenderState(GameRenderer renderer) {
		OverscanController.Layout layout = this.activeOverscanLayout;
		if (layout.active()) {
			WindowRenderState windowState = renderer.gameRenderState().windowRenderState;
			windowState.width = layout.outputWidth();
			windowState.height = layout.outputHeight();
		}
	}

	private boolean ensureGpuResources(
			VulkanDevice device, VulkanCommandEncoder vkEncoder, OverscanController.Layout layout, boolean wantAsync) {
		try {
			this.targets.ensureSize(
					device,
					vkEncoder,
					layout.worldWidth(),
					layout.worldHeight(),
					layout.outputWidth(),
					layout.outputHeight());
			this.syncPipeline.init(device);
			this.handMaskPipeline.init(device);
			if (wantAsync) {
				this.mailboxPool.ensureSize(
						device,
						vkEncoder,
						this.mailbox,
						layout.worldWidth(),
						layout.worldHeight(),
						layout.outputWidth(),
						layout.outputHeight());
			}
			return true;
		} catch (Throwable t) {
			if (!this.loggedInitFailure) {
				this.loggedInitFailure = true;
				Silicene.LOGGER.error(
						"Failed to initialize Silicene Vulkan reprojection resources; staying inactive.", t);
			}
			this.lifecycle.setVulkanBackendAvailable(false);
			return false;
		}
	}

	private OverscanController.Layout resolveFrameLayout(RenderTarget mainTarget) {
		OverscanController.Layout configured = this.activeOverscanLayout;
		return (configured.active()
						&& configured.worldWidth() == mainTarget.width
						&& configured.worldHeight() == mainTarget.height)
				? configured
				: OverscanController.Layout.identity(mainTarget.width, mainTarget.height);
	}

	private CameraPose captureRenderPose(GameRenderer renderer, OverscanController.Layout layout, long now) {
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

	private boolean tryCopyWorldToMailbox(
			VulkanDevice device, VulkanCommandEncoder vkEncoder, RenderTarget mainTarget) {
		if (!this.mailboxPool.isInitialized()) {
			return false;
		}
		long timelineSem = RenderPearlBridge.getTimelineSemaphore(vkEncoder);
		int writeSlot = this.mailbox.acquireWriteSlot(
				val -> RenderPearlBridge.queryTimelineCounter(device, timelineSem) >= val);
		if (writeSlot < 0) {
			return false;
		}
		long srcWorldVk = RenderPearlBridge.getVkImage(mainTarget.getColorTexture());
		if (srcWorldVk == 0L) {
			this.mailbox.abortWriteSlot(writeSlot);
			return false;
		}
		FrameMailbox.Slot slot = this.mailbox.getSlot(writeSlot);
		VkCommandBuffer cmdBuf = vkEncoder.allocateAndBeginTransientCommandBuffer();
		this.mailboxPool.recordCopyWorldIntoSlot(cmdBuf, srcWorldVk, mainTarget.width, mainTarget.height, slot);
		VK10.vkEndCommandBuffer(cmdBuf);
		vkEncoder.execute(cmdBuf);
		this.activeAsyncWriteSlot = writeSlot;
		return true;
	}

	private void captureIrisDepthAndMask(VulkanDevice device, VulkanCommandEncoder vkEncoder, int width, int height) {
		if (!this.irisCompat.isShaderPackInUse() || !this.handMaskPipeline.isInitialized()) {
			return;
		}
		Optional<IrisCompatBridge.DepthViews> depthViews = this.irisCompat.getHandDepthViews();
		if (depthViews.isEmpty()) {
			return;
		}
		IrisCompatBridge.DepthViews views = depthViews.get();
		VkCommandBuffer cmdBuf = vkEncoder.allocateAndBeginTransientCommandBuffer();
		this.handMaskPipeline.recordDispatch(
				device,
				cmdBuf,
				views.depthTex1View(),
				views.depthTex2View(),
				this.targets.worldDepthVkImageView(),
				this.targets.handMaskVkImageView(),
				width,
				height,
				IRIS_HAND_MASK_RADIUS,
				HandMaskDilatePipeline.MODE_IRIS);
		VK10.vkEndCommandBuffer(cmdBuf);
		vkEncoder.execute(cmdBuf);
		this.depthReadyThisFrame = true;
		this.handMaskReadyThisFrame = true;
	}

	private void captureVanillaDepthNoHandFallback(
			VulkanDevice device, VulkanCommandEncoder vkEncoder, RenderTarget mainTarget) {
		if (!this.handMaskPipeline.isInitialized() || !this.targets.isInitialized()) {
			return;
		}
		if (!this.vanillaPreHandDepthCaptured) {
			if (!mainTarget.hasDepth() || mainTarget.getDepthTextureView() == null) {
				return;
			}
			long mainDepthView = RenderPearlBridge.getVkImageView(mainTarget.getDepthTextureView());
			if (mainDepthView == 0L) {
				return;
			}
			VkCommandBuffer depthCmd = vkEncoder.allocateAndBeginTransientCommandBuffer();
			this.handMaskPipeline.recordDispatch(
					device,
					depthCmd,
					mainDepthView,
					mainDepthView,
					this.targets.worldDepthVkImageView(),
					this.targets.handMaskVkImageView(),
					mainTarget.width,
					mainTarget.height,
					0,
					HandMaskDilatePipeline.MODE_VANILLA_DEPTH_ONLY);
			VK10.vkEndCommandBuffer(depthCmd);
			vkEncoder.execute(depthCmd);
		}
		VkCommandBuffer maskCmd = vkEncoder.allocateAndBeginTransientCommandBuffer();
		this.handMaskPipeline.recordDispatch(
				device,
				maskCmd,
				this.targets.worldDepthVkImageView(),
				this.targets.worldDepthVkImageView(),
				this.targets.worldDepthVkImageView(),
				this.targets.handMaskVkImageView(),
				mainTarget.width,
				mainTarget.height,
				0,
				HandMaskDilatePipeline.MODE_NO_HAND_MASK);
		VK10.vkEndCommandBuffer(maskCmd);
		vkEncoder.execute(maskCmd);
		this.depthReadyThisFrame = true;
		this.handMaskReadyThisFrame = true;
	}

	private void prepareAsyncPublish(
			Minecraft mc, SiliceneConfig config, VulkanCommandEncoder vkEncoder, CameraPose renderPose) {
		this.asyncThread.setOutputTarget(resolveOutputTarget(mc, config));
		int writeSlot = this.activeAsyncWriteSlot;
		this.activeAsyncWriteSlot = -1;
		FrameMailbox.Slot slot = this.mailbox.getSlot(writeSlot);

		boolean copyDepth = this.depthReadyThisFrame;
		if (this.hudDrawnThisFrame || this.handMaskReadyThisFrame || copyDepth) {
			VkCommandBuffer cmdBuf = vkEncoder.allocateAndBeginTransientCommandBuffer();
			this.mailboxPool.recordCopyOverlaysIntoSlot(
					cmdBuf, this.targets, slot, this.hudDrawnThisFrame, this.handMaskReadyThisFrame, copyDepth);
			VK10.vkEndCommandBuffer(cmdBuf);
			vkEncoder.execute(cmdBuf);
		}

		this.pendingPublishSlot = writeSlot;
		this.pendingPublishPose = renderPose;
		this.pendingPublishLayout = this.capturedWorldLayout;
		this.pendingPublishHasHud = this.hudDrawnThisFrame;
		this.pendingPublishHasHandMask = this.handMaskReadyThisFrame;
		this.pendingPublishHasDepth = copyDepth;
		this.pendingTakeover = !this.swapchainTakenOver;
	}

	private void dispatchSyncFallback(
			Minecraft mc,
			VulkanDevice device,
			VulkanCommandEncoder vkEncoder,
			RenderTarget mainTarget,
			CameraPose renderPose) {
		if (mainTarget == null || mainTarget.getColorTexture() == null) {
			return;
		}
		CameraPose presentPose = (mc.gui.screen() != null) ? renderPose : this.poseSampler.getLatestPose();
		if (presentPose == null) {
			presentPose = renderPose;
		}
		boolean useSyncOverscanTarget = this.capturedWorldLayout.active()
				&& this.targets.syncPresentTarget() != null
				&& this.targets.syncPresentTarget().getColorTexture() != null;
		long destVkImage = useSyncOverscanTarget
				? RenderPearlBridge.getVkImage(this.targets.syncPresentTarget().getColorTexture())
				: RenderPearlBridge.getVkImage(mainTarget.getColorTexture());
		if (destVkImage == 0L) {
			return;
		}
		VkCommandBuffer cmdBuf = vkEncoder.allocateAndBeginTransientCommandBuffer();
		this.syncPipeline.recordDispatchSync(
				device,
				cmdBuf,
				this.targets,
				destVkImage,
				this.capturedWorldLayout,
				renderPose,
				presentPose,
				this.hudDrawnThisFrame,
				this.handMaskReadyThisFrame);
		VK10.vkEndCommandBuffer(cmdBuf);
		vkEncoder.execute(cmdBuf);
		this.syncOverscanBlitReady = useSyncOverscanTarget;
	}

	private void abortActiveAsyncWriteSlot() {
		if (this.activeAsyncWriteSlot >= 0) {
			this.mailbox.abortWriteSlot(this.activeAsyncWriteSlot);
			this.activeAsyncWriteSlot = -1;
		}
	}

	private static FramePacingPolicy.OutputTarget resolveOutputTarget(Minecraft mc, SiliceneConfig config) {
		boolean vsync = Boolean.TRUE.equals(mc.options.enableVsync().get());
		int maxFps = mc.options.framerateLimit().get();
		float refresh = 60.0f;
		VideoMode mode = mc.getWindow().getActiveVideoMode();
		if (mode != null) {
			refresh = mode.getRefreshRate();
		}
		return FramePacingPolicy.resolve(vsync, maxFps, refresh, config.isReprojectionInterpolation());
	}
}
