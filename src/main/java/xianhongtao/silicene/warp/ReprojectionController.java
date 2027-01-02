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
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.camera.CameraTracker;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.camera.RawMouseBridge;
import xianhongtao.silicene.config.SiliceneConfig;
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
	private final CameraTracker cameraTracker;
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
	private boolean loggedIrisDepthSizeMismatch;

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
	private volatile boolean lastInterpolationSetting = true;
	private volatile int lastHorizontalOverscanPercent = SiliceneConfig.DEFAULT_OVERSCAN_PERCENT;
	private volatile int lastVerticalOverscanPercent = SiliceneConfig.DEFAULT_OVERSCAN_PERCENT;
	private volatile OverscanController.Layout activeOverscanLayout = OverscanController.Layout.identity(0, 0);

	public ReprojectionController(ReprojectionLifecycleManager lifecycle, PoseSampler poseSampler) {
		this.lifecycle = lifecycle;
		this.poseSampler = poseSampler;
		this.cameraTracker = new CameraTracker(lifecycle, poseSampler);
		this.asyncThread = new AsyncReprojectionThread(lifecycle, poseSampler, this.mailbox, this.mailboxPool);
		this.cameraTracker.setPreRotationSampleListener(this.asyncThread::recordPreRotationSample);
		this.asyncThread.setFrameAgeListener(
				ageNanos -> this.cameraTracker.recordMeasuredFrameAgeNanos(ageNanos, System.nanoTime()));
	}

	public RawMouseBridge rawMouse() {
		return this.cameraTracker.rawMouse();
	}

	public boolean isSwapchainTakenOver() {
		return this.swapchainTakenOver && this.asyncThread.isRunning();
	}

	public void recordMidFrameSplits(int splitCount) {
		this.asyncThread.recordMidFrameSplits(splitCount);
	}

	// ---- Camera pre-rotation & overscan hooks ----

	public void onCameraSetRotation(Camera camera, float baseYaw, float basePitch) {
		this.cameraTracker.onCameraSetRotation(camera, baseYaw, basePitch);
	}

	public boolean shouldApplyPreRotation(Camera camera) {
		return this.cameraTracker.shouldApplyPreRotation(camera);
	}

	public float applyPreRotationYaw(float rawYaw) {
		return this.cameraTracker.applyPreRotationYaw(rawYaw);
	}

	public float applyPreRotationPitch(float rawPitch) {
		return this.cameraTracker.applyPreRotationPitch(rawPitch);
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
		this.asyncThread.setGuiOpen(mc.gui.screen() != null);
		this.cameraTracker.onBeforeRenderFrame(mc, isSwapchainTakenOver());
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
		this.cameraTracker.onCameraUpdated(camera, pivotPos);
	}

	public void onClientTick(Minecraft mc) {
		this.cameraTracker.onClientTick(mc);
	}

	public void onCameraEntityChanged() {
		this.cameraTracker.onCameraEntityChanged();
	}

	public void onServerTeleportOrRespawn() {
		this.cameraTracker.onServerTeleportOrRespawn();
	}

	public void onLevelProjectionMatrix(Matrix4f projectionMatrix) {
		this.cameraTracker.onLevelProjectionMatrix(projectionMatrix);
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
			this.cameraTracker.recordWorldFrameDurationNanos(now - this.lastWorldCaptureNanos);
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

		CameraPose renderPose = this.cameraTracker.captureRenderPose(renderer, frameLayout, now);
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
				if (optDevice.isPresent()
						&& optVkEncoder.isPresent()
						&& renderPose != null
						&& this.depthReadyThisFrame) {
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
		this.cameraTracker.onEndOfFrame();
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
		this.swapchainTakenOver = true;
		this.asyncThread.setGuiOpen(mc.gui.screen() != null);
		this.cameraTracker.startRawMouse(mc);
	}

	public void drainAndDestroy() {
		this.swapchainTakenOver = false;
		this.pendingTakeover = false;
		this.cameraTracker.stopRawMouseAndRestoreSdl();

		abortActiveAsyncWriteSlot();
		if (this.pendingPublishSlot >= 0) {
			this.mailbox.abortWriteSlot(this.pendingPublishSlot);
			this.pendingPublishSlot = -1;
		}
		this.pendingPublishPose = null;
		this.lastWorldCaptureNanos = 0L;
		this.worldCapturedThisFrame = false;
		this.hudDrawnThisFrame = false;
		this.handMaskReadyThisFrame = false;
		this.depthReadyThisFrame = false;
		this.vanillaPreHandDepthCaptured = false;
		this.syncOverscanBlitReady = false;
		this.activeOverscanLayout = OverscanController.Layout.identity(0, 0);
		this.capturedWorldLayout = OverscanController.Layout.identity(0, 0);

		VulkanDevice device = RenderPearlBridge.getVulkanDevice().orElse(null);
		boolean safeToDestroy = this.asyncThread.stopAndDestroy(device);
		if (safeToDestroy) {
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
		} else {
			Silicene.LOGGER.error(
					"Skipping controller Vulkan resource destruction after incomplete async drain to avoid GPU use-after-free.");
			this.mailboxPool.clearHandlesOnly(this.mailbox);
			this.mailbox.resetAll();
			this.handMaskPipeline.clearHandlesOnly();
			this.syncPipeline.clearHandlesOnly();
			if (RenderSystem.isOnRenderThread()) {
				this.targets.clearHandlesOnly();
			}
		}
		this.cameraTracker.resetState();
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
			if (wantAsync
					&& this.mailboxPool.needsResize(
							layout.worldWidth(), layout.worldHeight(), layout.outputWidth(), layout.outputHeight())) {
				boolean resized = this.asyncThread.runWhenDrained(
						() -> {
							abortActiveAsyncWriteSlot();
							if (this.pendingPublishSlot >= 0) {
								this.mailbox.abortWriteSlot(this.pendingPublishSlot);
								this.pendingPublishSlot = -1;
							}
							this.pendingPublishPose = null;
							this.mailbox.resetAll();
							this.mailboxPool.ensureSize(
									device,
									vkEncoder,
									this.mailbox,
									layout.worldWidth(),
									layout.worldHeight(),
									layout.outputWidth(),
									layout.outputHeight());
						},
						null,
						"mailboxPool.ensureSize");
				if (!resized) {
					return false;
				}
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
		if (views.width() != width || views.height() != height) {
			if (!this.loggedIrisDepthSizeMismatch) {
				this.loggedIrisDepthSizeMismatch = true;
				Silicene.LOGGER.warn(
						"Skipping Iris depth capture due to resolution mismatch: depth={}x{}, world={}x{}",
						views.width(),
						views.height(),
						width,
						height);
			}
			return;
		}
		this.loggedIrisDepthSizeMismatch = false;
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
		} else if (presentPose != renderPose) {
			presentPose = presentPose.withEffects(renderPose.effects());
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
		float refresh = 60.0f;
		VideoMode mode = mc.getWindow().getActiveVideoMode();
		if (mode != null) {
			refresh = mode.getRefreshRate();
		}
		return FramePacingPolicy.resolve(
				vsync, config.getOutputFpsLimit(), refresh, config.isReprojectionInterpolation());
	}
}
