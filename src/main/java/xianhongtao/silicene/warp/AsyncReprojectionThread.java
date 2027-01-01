package xianhongtao.silicene.warp;

import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;
import net.minecraft.client.Minecraft;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.state.ReprojectionLifecycleManager;
import xianhongtao.silicene.state.ResetReason;
import xianhongtao.silicene.vulkan.AsyncSwapchainPresenter;
import xianhongtao.silicene.vulkan.MailboxGpuPool;
import xianhongtao.silicene.vulkan.RenderPearlBridge;
import xianhongtao.silicene.vulkan.Reprojection6DofPipeline;
import xianhongtao.silicene.vulkan.ReprojectionComputePipeline;

import java.nio.LongBuffer;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;

/**
 * Dedicated consumer thread that owns frame pacing, Windows 1 ms timer boost, Vulkan command-pool
 * / fence / compute-pipeline resources, and delegates per-frame presentation to
 * {@link AsyncSwapchainPresenter} and metrics to {@link ReprojectionTelemetry}.
 */
public final class AsyncReprojectionThread {
	// Keep 1 frame in flight so late-latched poses present immediately without extra queueing latency.
	private static final int FRAMES_IN_FLIGHT = 1;
	private static final long IDLE_PARK_NANOS = 500_000L;
	private static final long SPIN_THRESHOLD_NANOS = 2_000_000L;
	private static final boolean IS_WINDOWS =
			System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private final ReprojectionLifecycleManager lifecycle;
	private final PoseSampler poseSampler;
	private final FrameMailbox mailbox;
	private final MailboxGpuPool gpuPool;
	private final ReprojectionComputePipeline[] pipelines = new ReprojectionComputePipeline[FRAMES_IN_FLIGHT];
	private final Reprojection6DofPipeline[] pipelines6Dof = new Reprojection6DofPipeline[FRAMES_IN_FLIGHT];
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
	private VulkanQueue execQueue;
	private boolean usingDedicatedComputeQueue;
	private boolean sharesGraphicsQueue;
	private long commandPool;
	private final VkCommandBuffer[] commandBuffers = new VkCommandBuffer[FRAMES_IN_FLIGHT];
	private final long[] frameFences = new long[FRAMES_IN_FLIGHT];
	private final long[] acquireFences = new long[FRAMES_IN_FLIGHT];
	private final long[] renderFinishedSemaphores = new long[FRAMES_IN_FLIGHT];
	private int frameSlotIndex;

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
			this.pipelines[i] = new ReprojectionComputePipeline();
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
		this.device = device;
		this.surface = surface;
		this.dxgiSurface = null;
		this.presenter.resetDxgiFenceState();
		this.timelineSemaphore = timelineSemaphore;
		startLoopLocked(device);
	}

	public synchronized void startOrResumeDxgi(
			VulkanDevice device, D3D12GpuSurface dxgiSurface, long timelineSemaphore) {
		this.device = device;
		this.surface = null;
		this.dxgiSurface = dxgiSurface;
		this.presenter.resetDxgiFenceState();
		this.timelineSemaphore = timelineSemaphore;
		startLoopLocked(device);
	}

	private void startLoopLocked(VulkanDevice device) {
		if (this.commandPool == 0L) {
			initVulkanObjects(device);
		}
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
			this.pipelines[i].init(device);
			this.pipelines6Dof[i].init(device);
		}

		VulkanQueue graphics = device.graphicsQueue();
		VulkanQueue compute = device.computeQueue();
		boolean distinctCompute = compute != null
				&& compute.vkQueue().address() != graphics.vkQueue().address();
		if (distinctCompute) {
			this.execQueue = compute;
			this.usingDedicatedComputeQueue = true;
			this.sharesGraphicsQueue = false;
			Silicene.LOGGER.info(
					"Silicene async reprojection using dedicated compute queue (family {}, framesInFlight={}).",
					compute.queueFamilyIndex(),
					FRAMES_IN_FLIGHT);
		} else {
			this.execQueue = graphics;
			this.usingDedicatedComputeQueue = false;
			this.sharesGraphicsQueue = true;
			Silicene.LOGGER.info(
					"Silicene async reprojection falling back to shared graphics queue (family {}, framesInFlight={}).",
					graphics.queueFamilyIndex(),
					FRAMES_IN_FLIGHT);
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
					.sType$Default()
					.queueFamilyIndex(this.execQueue.queueFamilyIndex())
					.flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT);
			LongBuffer pPool = stack.mallocLong(1);
			AsyncSwapchainPresenter.checkVk(
					VK10.vkCreateCommandPool(device.vkDevice(), poolInfo, null, pPool), "vkCreateCommandPool");
			this.commandPool = pPool.get(0);

			VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack)
					.sType$Default()
					.commandPool(this.commandPool)
					.level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
					.commandBufferCount(FRAMES_IN_FLIGHT);
			PointerBuffer pCmd = stack.mallocPointer(FRAMES_IN_FLIGHT);
			AsyncSwapchainPresenter.checkVk(
					VK10.vkAllocateCommandBuffers(device.vkDevice(), allocInfo, pCmd), "vkAllocateCommandBuffers");

			VkFenceCreateInfo signaledFence =
					VkFenceCreateInfo.calloc(stack).sType$Default().flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
			VkFenceCreateInfo unsignaledFence =
					VkFenceCreateInfo.calloc(stack).sType$Default().flags(0);
			VkSemaphoreCreateInfo semInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
			LongBuffer pHandle = stack.mallocLong(1);

			for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
				this.commandBuffers[i] = new VkCommandBuffer(pCmd.get(i), device.vkDevice());
				AsyncSwapchainPresenter.checkVk(
						VK10.vkCreateFence(device.vkDevice(), signaledFence, null, pHandle), "vkCreateFence(submit)");
				this.frameFences[i] = pHandle.get(0);
				AsyncSwapchainPresenter.checkVk(
						VK10.vkCreateFence(device.vkDevice(), unsignaledFence, null, pHandle),
						"vkCreateFence(acquire)");
				this.acquireFences[i] = pHandle.get(0);
				AsyncSwapchainPresenter.checkVk(
						VK10.vkCreateSemaphore(device.vkDevice(), semInfo, null, pHandle),
						"vkCreateSemaphore(finished)");
				this.renderFinishedSemaphores[i] = pHandle.get(0);
			}
			this.frameSlotIndex = 0;
		}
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
			long timelineSem = this.timelineSemaphore;
			if (dev == null || (dxgi == null && surf == null) || timelineSem == 0L || !this.gpuPool.isInitialized()) {
				LockSupport.parkNanos(IDLE_PARK_NANOS);
				continue;
			}

			if (!this.mailbox.hasAnyCompletedSlot(
					val -> RenderPearlBridge.queryTimelineCounter(dev, timelineSem) >= val)) {
				this.telemetry.recordNoSlotHit();
				LockSupport.parkNanos(IDLE_PARK_NANOS);
				continue;
			}

			int f = this.frameSlotIndex;
			this.frameSlotIndex = (this.frameSlotIndex + 1) % FRAMES_IN_FLIGHT;
			AsyncSwapchainPresenter.FrameContext ctx = new AsyncSwapchainPresenter.FrameContext(
					dev,
					this.execQueue,
					this.usingDedicatedComputeQueue,
					this.sharesGraphicsQueue,
					f,
					this.commandBuffers[f],
					this.frameFences[f],
					this.acquireFences[f],
					this.renderFinishedSemaphores[f],
					this.pipelines[f],
					this.pipelines6Dof[f],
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
					this.telemetry.maybeLog(target, isDxgi, this.usingDedicatedComputeQueue);
				}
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
		this.paused = true;
		Thread t = this.thread;
		if (t != null) {
			LockSupport.unpark(t);
		}
		long deadline = System.nanoTime() + 1_000_000_000L;
		while (this.inFrame && System.nanoTime() < deadline) {
			Thread.onSpinWait();
		}
		VulkanDevice dev = this.device;
		if (dev != null) {
			for (long fence : this.frameFences) {
				if (fence != 0L) {
					VK10.vkWaitForFences(dev.vkDevice(), fence, true, Long.MAX_VALUE);
				}
			}
		}
		this.presenter.drainPendingDxgi(this.dxgiSurface);
	}

	public synchronized void stopAndDestroy(VulkanDevice dev) {
		pauseAndDrain();
		this.running = false;
		Thread t = this.thread;
		if (t != null && t != Thread.currentThread()) {
			LockSupport.unpark(t);
			try {
				t.join(1_000L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		this.thread = null;

		VulkanDevice vkDev = dev != null ? dev : this.device;
		if (vkDev != null) {
			for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
				if (this.frameFences[i] != 0L) {
					VK10.vkDestroyFence(vkDev.vkDevice(), this.frameFences[i], null);
				}
				if (this.acquireFences[i] != 0L) {
					VK10.vkDestroyFence(vkDev.vkDevice(), this.acquireFences[i], null);
				}
				if (this.renderFinishedSemaphores[i] != 0L) {
					VK10.vkDestroySemaphore(vkDev.vkDevice(), this.renderFinishedSemaphores[i], null);
				}
				this.pipelines[i].destroy(vkDev);
				this.pipelines6Dof[i].destroy(vkDev);
			}
			if (this.commandPool != 0L) {
				VK10.vkDestroyCommandPool(vkDev.vkDevice(), this.commandPool, null);
			}
		}
		for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
			this.frameFences[i] = 0L;
			this.acquireFences[i] = 0L;
			this.renderFinishedSemaphores[i] = 0L;
			this.commandBuffers[i] = null;
		}
		this.commandPool = 0L;
		this.execQueue = null;
		this.usingDedicatedComputeQueue = false;
		this.sharesGraphicsQueue = false;
		this.device = null;
		this.surface = null;
		this.dxgiSurface = null;
		this.presenter.resetDxgiFenceState();
		this.timelineSemaphore = 0L;
	}

	private interface WinMm extends StdCallLibrary {
		WinMm INSTANCE = Native.load("winmm", WinMm.class);

		int timeBeginPeriod(int uPeriod);

		int timeEndPeriod(int uPeriod);
	}
}
