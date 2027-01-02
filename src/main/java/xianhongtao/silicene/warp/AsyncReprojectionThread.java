package xianhongtao.silicene.warp;

import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.mixin.accessor.VulkanGpuSurfaceAccessor;
import xianhongtao.silicene.state.ReprojectionLifecycleManager;
import xianhongtao.silicene.state.ResetReason;
import xianhongtao.silicene.vulkan.AsyncSwapchainPresenter;
import xianhongtao.silicene.vulkan.FrameSlotRing;
import xianhongtao.silicene.vulkan.GpuLifecycleGate;
import xianhongtao.silicene.vulkan.MailboxGpuPool;
import xianhongtao.silicene.vulkan.RenderPearlBridge;
import xianhongtao.silicene.vulkan.Reprojection6DofPipeline;
import xianhongtao.silicene.vulkan.SerializedQueue;

import java.nio.LongBuffer;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;

/**
 * Dedicated consumer thread that owns frame pacing, Windows 1 ms timer boost, and delegates
 * per-frame Vulkan synchronization to {@link FrameSlotRing}, {@link SerializedQueue},
 * {@link GpuLifecycleGate}, {@link AsyncSwapchainPresenter}, and {@link ReprojectionTelemetry}.
 */
public final class AsyncReprojectionThread {
	// Keep 1 frame in flight so late-latched poses present immediately without extra queueing latency.
	private static final int FRAMES_IN_FLIGHT = 1;
	private static final long IDLE_PARK_NANOS = 500_000L;
	private static final long SPIN_THRESHOLD_NANOS = 2_000_000L;
	private static final long DRAIN_FENCE_TIMEOUT_NANOS = 2_000_000_000L;
	private static final long STOP_JOIN_TIMEOUT_MS = 1_000L;
	private static final boolean IS_WINDOWS =
			System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private final ReprojectionLifecycleManager lifecycle;
	private final PoseSampler poseSampler;
	private final FrameMailbox mailbox;
	private final MailboxGpuPool gpuPool;
	private final Reprojection6DofPipeline[] pipelines6Dof = new Reprojection6DofPipeline[FRAMES_IN_FLIGHT];
	private final FrameSlotRing frameSlots = new FrameSlotRing(FRAMES_IN_FLIGHT);
	private final GpuLifecycleGate lifecycleGate = new GpuLifecycleGate();
	private final AsyncSwapchainPresenter presenter = new AsyncSwapchainPresenter();
	private final ReprojectionTelemetry telemetry = new ReprojectionTelemetry();

	private volatile boolean running;
	private volatile boolean paused = true;
	private volatile boolean inFrame;
	private volatile boolean guiOpen;
	private volatile FramePacingPolicy.OutputTarget outputTarget = new FramePacingPolicy.OutputTarget(true, 60.0, true);

	private volatile VulkanDevice device;
	private volatile VulkanGpuSurface surface;
	private volatile D3D12GpuSurface dxgiSurface;
	private volatile long timelineSemaphore;

	private Thread thread;
	private SerializedQueue serializedQueue;
	private volatile long[] renderFinishedSemaphores = new long[0];
	private long semaphoreSwapchainHandle;

	public AsyncReprojectionThread(
			ReprojectionLifecycleManager lifecycle,
			PoseSampler poseSampler,
			FrameMailbox mailbox,
			MailboxGpuPool gpuPool) {
		this.lifecycle = lifecycle;
		this.poseSampler = poseSampler;
		this.mailbox = mailbox;
		this.gpuPool = gpuPool;
		for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
			this.pipelines6Dof[i] = new Reprojection6DofPipeline();
		}
	}

	public boolean isRunning() {
		return this.running && !this.paused;
	}

	public void setGuiOpen(boolean guiOpen) {
		this.guiOpen = guiOpen;
	}

	public void setFrameAgeListener(LongConsumer frameAgeListener) {
		this.telemetry.setFrameAgeListener(frameAgeListener);
	}

	public void setOutputTarget(FramePacingPolicy.OutputTarget target) {
		if (target != null) {
			this.outputTarget = target;
		}
	}

	public void recordWorldFrameSubmitted() {
		this.telemetry.recordWorldFrameSubmitted();
	}

	public void recordMidFrameSplits(int splitCount) {
		this.telemetry.recordMidFrameSplits(splitCount);
	}

	public void recordPreRotationSample(float yawDeltaDeg, float pitchDeltaDeg) {
		this.telemetry.recordPreRotationSample(yawDeltaDeg, pitchDeltaDeg);
	}

	public synchronized void startOrResume(VulkanDevice device, VulkanGpuSurface surface, long timelineSemaphore) {
		VulkanDevice previousDevice = this.device;
		this.device = device;
		this.surface = surface;
		this.dxgiSurface = null;
		this.presenter.resetDxgiFenceState();
		this.timelineSemaphore = timelineSemaphore;
		ensureRenderFinishedSemaphoresLocked(device, previousDevice, surface);
		startLoopLocked(device);
	}

	public synchronized void startOrResumeDxgi(
			VulkanDevice device, D3D12GpuSurface dxgiSurface, long timelineSemaphore) {
		VulkanDevice previousDevice = this.device;
		if (this.renderFinishedSemaphores.length > 0) {
			VulkanDevice destroyDev = previousDevice != null ? previousDevice : device;
			this.lifecycleGate.runWhenDrained(
					this::pauseAndDrainInternal,
					() -> destroyRenderFinishedSemaphoresLocked(destroyDev),
					() -> {
						this.renderFinishedSemaphores = new long[0];
						this.semaphoreSwapchainHandle = 0L;
					},
					"WSI-to-DXGI semaphore teardown");
		}
		this.device = device;
		this.surface = null;
		this.dxgiSurface = dxgiSurface;
		this.presenter.resetDxgiFenceState();
		this.timelineSemaphore = timelineSemaphore;
		startLoopLocked(device);
	}

	private void ensureRenderFinishedSemaphoresLocked(
			VulkanDevice device, VulkanDevice previousDevice, VulkanGpuSurface surface) {
		long swapchain = 0L;
		int imageCount = 0;
		if (surface != null) {
			VulkanGpuSurfaceAccessor surfAcc = (VulkanGpuSurfaceAccessor) surface;
			swapchain = surfAcc.silicene$getSwapchain();
			LongList swapImages = surfAcc.silicene$getSwapchainImages();
			imageCount = swapImages != null ? swapImages.size() : 0;
		}
		if (swapchain != 0L
				&& imageCount > 0
				&& swapchain == this.semaphoreSwapchainHandle
				&& this.renderFinishedSemaphores.length == imageCount) {
			return;
		}
		if (this.renderFinishedSemaphores.length > 0) {
			VulkanDevice destroyDev = previousDevice != null ? previousDevice : device;
			this.lifecycleGate.runWhenDrained(
					this::pauseAndDrainInternal,
					() -> destroyRenderFinishedSemaphoresLocked(destroyDev),
					() -> {
						this.renderFinishedSemaphores = new long[0];
						this.semaphoreSwapchainHandle = 0L;
					},
					"WSI swapchain semaphore recreate");
		}
		if (device == null || swapchain == 0L || imageCount <= 0) {
			return;
		}

		long[] semaphores = new long[imageCount];
		int created = 0;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkSemaphoreCreateInfo semInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
			LongBuffer pHandle = stack.mallocLong(1);
			for (int i = 0; i < imageCount; i++) {
				AsyncSwapchainPresenter.checkVk(
						VK10.vkCreateSemaphore(device.vkDevice(), semInfo, null, pHandle),
						"vkCreateSemaphore(finished)");
				semaphores[i] = pHandle.get(0);
				created++;
			}
		} catch (Throwable t) {
			for (int i = 0; i < created; i++) {
				if (semaphores[i] != 0L) {
					VK10.vkDestroySemaphore(device.vkDevice(), semaphores[i], null);
				}
			}
			throw t;
		}
		this.renderFinishedSemaphores = semaphores;
		this.semaphoreSwapchainHandle = swapchain;
	}

	private void destroyRenderFinishedSemaphoresLocked(VulkanDevice vkDev) {
		long[] semaphores = this.renderFinishedSemaphores;
		if (vkDev != null && semaphores.length > 0) {
			for (long sem : semaphores) {
				if (sem != 0L) {
					VK10.vkDestroySemaphore(vkDev.vkDevice(), sem, null);
				}
			}
		}
		this.renderFinishedSemaphores = new long[0];
		this.semaphoreSwapchainHandle = 0L;
	}

	private void startLoopLocked(VulkanDevice device) {
		if (!this.frameSlots.isInitialized() || this.serializedQueue == null) {
			initVulkanObjects(device);
		}
		this.serializedQueue.resetDeviceLost();
		this.telemetry.resetWindow();

		this.paused = false;
		if (!this.running || this.thread == null || !this.thread.isAlive()) {
			this.running = true;
			this.thread = new Thread(this::runLoop, "silicene-async-reproj");
			this.thread.setDaemon(true);
			this.thread.setPriority(Thread.MAX_PRIORITY - 1);
			this.thread.start();
		} else {
			LockSupport.unpark(this.thread);
		}
	}

	private void initVulkanObjects(VulkanDevice device) {
		for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
			this.pipelines6Dof[i].init(device);
		}

		this.serializedQueue = SerializedQueue.selectForDevice(device);
		if (this.serializedQueue.isDedicatedCompute()) {
			Silicene.LOGGER.info(
					"Silicene async reprojection using dedicated compute queue (family {}, framesInFlight={}).",
					this.serializedQueue.queueFamilyIndex(),
					FRAMES_IN_FLIGHT);
		} else {
			Silicene.LOGGER.info(
					"Silicene async reprojection falling back to shared graphics queue (family {}, framesInFlight={}).",
					this.serializedQueue.queueFamilyIndex(),
					FRAMES_IN_FLIGHT);
		}
		this.frameSlots.init(device, this.serializedQueue.queueFamilyIndex());
	}

	private void requestSwapchainResetOnRenderThread() {
		this.paused = true;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> this.lifecycle.requestReset(ResetReason.SWAPCHAIN_RECREATE));
		}
	}

	private void runLoop() {
		boolean timerBoosted = false;
		if (IS_WINDOWS) {
			try {
				timerBoosted = (WinMm.INSTANCE.timeBeginPeriod(1) == 0);
			} catch (Throwable ignored) {
			}
		}
		try {
			runLoopBody();
		} finally {
			if (timerBoosted) {
				try {
					WinMm.INSTANCE.timeEndPeriod(1);
				} catch (Throwable ignored) {
				}
			}
		}
	}

	private void runLoopBody() {
		long nextFrameDeadlineNanos = System.nanoTime();
		while (this.running) {
			if (this.paused) {
				LockSupport.parkNanos(IDLE_PARK_NANOS);
				nextFrameDeadlineNanos = System.nanoTime();
				this.telemetry.resetGap();
				continue;
			}

			FramePacingPolicy.OutputTarget target = this.outputTarget;
			if (!target.alignToVBlank() && target.targetFps() > 0.0) {
				long interval = FramePacingPolicy.frameIntervalNanos(target.targetFps());
				long now = System.nanoTime();
				if (now < nextFrameDeadlineNanos) {
					long remaining = nextFrameDeadlineNanos - now;
					if (remaining > SPIN_THRESHOLD_NANOS) {
						LockSupport.parkNanos(remaining - SPIN_THRESHOLD_NANOS);
					} else {
						Thread.onSpinWait();
					}
					continue;
				}
				nextFrameDeadlineNanos += interval;
				if (nextFrameDeadlineNanos < now - interval) {
					nextFrameDeadlineNanos = now + interval;
				}
			}

			VulkanDevice dev = this.device;
			D3D12GpuSurface dxgi = this.dxgiSurface;
			VulkanGpuSurface surf = this.surface;
			SerializedQueue queue = this.serializedQueue;
			long timelineSem = this.timelineSemaphore;
			if (dev == null
					|| queue == null
					|| queue.isDeviceLost()
					|| (dxgi == null && surf == null)
					|| timelineSem == 0L
					|| !this.gpuPool.isInitialized()) {
				LockSupport.parkNanos(IDLE_PARK_NANOS);
				continue;
			}

			int nextSlot = this.frameSlots.peekNextSlotIndex();
			if (!this.frameSlots.hasInFlightSlot(nextSlot)
					&& !this.mailbox.hasAnyCompletedSlot(
							val -> RenderPearlBridge.queryTimelineCounter(dev, timelineSem) >= val)) {
				this.telemetry.recordNoSlotHit();
				LockSupport.parkNanos(IDLE_PARK_NANOS);
				continue;
			}

			AsyncSwapchainPresenter.FrameContext ctx = new AsyncSwapchainPresenter.FrameContext(
					dev,
					queue,
					this.frameSlots,
					this.renderFinishedSemaphores,
					this.pipelines6Dof,
					this.gpuPool,
					this.mailbox,
					this.poseSampler,
					timelineSem,
					this.guiOpen,
					this.telemetry);

			boolean isDxgi = (dxgi != null);
			this.inFrame = true;
			try {
				AsyncSwapchainPresenter.Outcome outcome = isDxgi
						? this.presenter.renderAndPresentDxgi(ctx, dxgi)
						: this.presenter.renderAndPresentVulkanWsi(ctx, surf);
				if (outcome == AsyncSwapchainPresenter.Outcome.NEEDS_RESET) {
					requestSwapchainResetOnRenderThread();
				} else if (outcome == AsyncSwapchainPresenter.Outcome.NO_SLOT_OR_BUSY) {
					LockSupport.parkNanos(IDLE_PARK_NANOS);
				} else {
					this.telemetry.maybeLog(target, isDxgi, queue.isDedicatedCompute());
				}
			} catch (SerializedQueue.DeviceLostException e) {
				Silicene.LOGGER.error("Stopping async reprojection after Vulkan device loss.", e);
				this.paused = true;
				requestSwapchainResetOnRenderThread();
			} catch (Throwable t) {
				Silicene.LOGGER.error(
						"Async {} reprojection frame failed; scheduling reset on render thread.",
						isDxgi ? "DXGI" : "Vulkan",
						t);
				requestSwapchainResetOnRenderThread();
			} finally {
				this.inFrame = false;
			}
		}
	}

	public void pauseAndDrain() {
		pauseAndDrainInternal();
	}

	/**
	 * Runs {@code safeMutation} only after confirming the async consumer thread and all in-flight
	 * GPU fences are drained; otherwise runs {@code onIncompleteDrain} to avoid GPU use-after-free.
	 * If the thread was actively running before the drain and the mutation succeeds, it is resumed.
	 */
	public synchronized boolean runWhenDrained(Runnable safeMutation, Runnable onIncompleteDrain, String context) {
		boolean wasActive = this.running && !this.paused;
		boolean drained = this.lifecycleGate.runWhenDrained(
				this::pauseAndDrainInternal, safeMutation, onIncompleteDrain, context);
		if (drained && wasActive && this.running) {
			this.paused = false;
			Thread t = this.thread;
			if (t != null) {
				LockSupport.unpark(t);
			}
		}
		return drained;
	}

	private boolean pauseAndDrainInternal() {
		this.paused = true;
		Thread t = this.thread;
		if (t != null) {
			LockSupport.unpark(t);
		}
		long deadline = System.nanoTime() + 1_000_000_000L;
		while (this.inFrame && System.nanoTime() < deadline) {
			Thread.onSpinWait();
		}
		if (this.inFrame) {
			Silicene.LOGGER.warn("Async reprojection thread remained in frame after pauseAndDrain wait.");
		}
		boolean gpuDrained = this.frameSlots.drainAll(this.device, this.mailbox, DRAIN_FENCE_TIMEOUT_NANOS);
		if (gpuDrained) {
			this.presenter.drainPendingDxgi(this.dxgiSurface);
		}
		return gpuDrained && !this.inFrame;
	}

	static boolean canDestroyVulkanResources(boolean threadStopped, boolean gpuDrained) {
		return threadStopped && gpuDrained;
	}

	static boolean awaitThreadExit(Thread thread, long timeoutMs) {
		if (thread == null || thread == Thread.currentThread()) {
			return true;
		}
		LockSupport.unpark(thread);
		try {
			thread.join(timeoutMs);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return !thread.isAlive();
	}

	public synchronized boolean stopAndDestroy(VulkanDevice dev) {
		this.paused = true;
		this.running = false;
		Thread t = this.thread;
		boolean threadStopped = awaitThreadExit(t, STOP_JOIN_TIMEOUT_MS);
		this.thread = null;

		VulkanDevice vkDev = dev != null ? dev : this.device;
		boolean drained = this.lifecycleGate.runWhenDrained(
				() -> {
					boolean gpuDrained = false;
					if (threadStopped) {
						gpuDrained = this.frameSlots.drainAll(vkDev, this.mailbox, DRAIN_FENCE_TIMEOUT_NANOS);
						if (gpuDrained) {
							this.presenter.drainPendingDxgi(this.dxgiSurface);
						}
					}
					return canDestroyVulkanResources(threadStopped, gpuDrained);
				},
				() -> {
					this.frameSlots.destroy(vkDev, this.mailbox);
					if (vkDev != null) {
						for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
							this.pipelines6Dof[i].destroy(vkDev);
						}
						destroyRenderFinishedSemaphoresLocked(vkDev);
					} else {
						this.renderFinishedSemaphores = new long[0];
						this.semaphoreSwapchainHandle = 0L;
					}
				},
				() -> {
					for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
						this.pipelines6Dof[i] = new Reprojection6DofPipeline();
					}
					this.frameSlots.clearHandlesOnly();
					this.renderFinishedSemaphores = new long[0];
					this.semaphoreSwapchainHandle = 0L;
				},
				"stopAndDestroy");
		this.serializedQueue = null;
		this.device = null;
		this.surface = null;
		this.dxgiSurface = null;
		this.presenter.resetDxgiFenceState();
		this.timelineSemaphore = 0L;
		return drained;
	}

	private interface WinMm extends StdCallLibrary {
		WinMm INSTANCE = Native.load("winmm", WinMm.class);

		int timeBeginPeriod(int uPeriod);

		int timeEndPeriod(int uPeriod);
	}
}
