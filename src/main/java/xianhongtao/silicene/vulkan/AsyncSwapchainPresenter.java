package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandAllocator;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Fence;
import com.mojang.renderpearl.util.dx.d3d12.D3D12GraphicsCommandList;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Resource;
import com.mojang.renderpearl.util.dx.dxgi.DXGISwapchain3;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.mixin.accessor.D3D12GpuSurfaceAccessor;
import xianhongtao.silicene.mixin.accessor.VulkanGpuSurfaceAccessor;
import xianhongtao.silicene.warp.FrameMailbox;
import xianhongtao.silicene.warp.ReprojectionTelemetry;

import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Executes a single late-latched 3DoF reprojection compute dispatch and presents it via either:
 * <ul>
 *     <li><b>Route B (Windows DXGI)</b>: Vulkan high-priority compute -> shared imported image -> D3D12 copy + DXGI Flip-Model present.</li>
 *     <li><b>Route A (Vulkan WSI)</b>: Vulkan acquire -> compute -> copy -> {@code vkQueuePresentKHR}.</li>
 * </ul>
 */
public final class AsyncSwapchainPresenter {
	private static final long ACQUIRE_TIMEOUT_NANOS = 100_000_000L;

	private final InFlightSlotTracker inFlightSlots;
	private volatile long lastDxgiDoneFenceValue;

	public AsyncSwapchainPresenter() {
		this(1);
	}

	public AsyncSwapchainPresenter(int framesInFlight) {
		this.inFlightSlots = new InFlightSlotTracker(framesInFlight);
	}

	public enum Outcome {
		PRESENTED,
		NO_SLOT_OR_BUSY,
		NEEDS_RESET
	}

	public record FrameContext(
			VulkanDevice device,
			VulkanQueue execQueue,
			boolean usingDedicatedComputeQueue,
			boolean sharesGraphicsQueue,
			int frameSlot,
			VkCommandBuffer cmdBuf,
			long frameFence,
			long acquireFence,
			long[] renderFinishedSemaphores,
			Reprojection6DofPipeline pipeline6Dof,
			MailboxGpuPool gpuPool,
			FrameMailbox mailbox,
			PoseSampler poseSampler,
			long timelineSemaphore,
			boolean guiOpen,
			ReprojectionTelemetry telemetry) {}

	/**
	 * Tracks mailbox read-slot pairs currently referenced by in-flight GPU submissions per frame slot.
	 * Slots are only released after the corresponding frame fence completes or during drain/shutdown.
	 */
	public static final class InFlightSlotTracker {
		private final int[] currentSlots;
		private final int[] historySlots;

		public InFlightSlotTracker(int framesInFlight) {
			if (framesInFlight <= 0) {
				throw new IllegalArgumentException("framesInFlight must be positive: " + framesInFlight);
			}
			this.currentSlots = new int[framesInFlight];
			this.historySlots = new int[framesInFlight];
			Arrays.fill(this.currentSlots, -1);
			Arrays.fill(this.historySlots, -1);
		}

		public synchronized boolean hasInFlight(int frameSlot) {
			return this.currentSlots[frameSlot] >= 0 || this.historySlots[frameSlot] >= 0;
		}

		public synchronized void recordSubmitted(int frameSlot, int currentSlot, int historySlot) {
			this.currentSlots[frameSlot] = currentSlot;
			this.historySlots[frameSlot] = historySlot;
		}

		public synchronized boolean releaseFrameSlot(int frameSlot, FrameMailbox mailbox) {
			int current = this.currentSlots[frameSlot];
			int history = this.historySlots[frameSlot];
			this.currentSlots[frameSlot] = -1;
			this.historySlots[frameSlot] = -1;
			if (current >= 0 || history >= 0) {
				if (mailbox != null) {
					mailbox.releaseReadPair(current, history);
				}
				return true;
			}
			return false;
		}

		public synchronized int releaseAll(FrameMailbox mailbox) {
			int released = 0;
			for (int i = 0; i < this.currentSlots.length; i++) {
				if (releaseFrameSlot(i, mailbox)) {
					released++;
				}
			}
			return released;
		}
	}

	public boolean hasInFlightSlot(int frameSlot) {
		return this.inFlightSlots.hasInFlight(frameSlot);
	}

	public boolean releaseInFlightSlot(int frameSlot, FrameMailbox mailbox) {
		return this.inFlightSlots.releaseFrameSlot(frameSlot, mailbox);
	}

	public int releaseAllInFlightSlots(FrameMailbox mailbox) {
		return this.inFlightSlots.releaseAll(mailbox);
	}

	public static long selectRenderFinishedSemaphore(long[] semaphores, int imageIndex) {
		if (semaphores == null || imageIndex < 0 || imageIndex >= semaphores.length) {
			return VK10.VK_NULL_HANDLE;
		}
		return semaphores[imageIndex];
	}

	public void resetDxgiFenceState() {
		this.lastDxgiDoneFenceValue = 0L;
	}

	public void drainPendingDxgi(D3D12GpuSurface dxgiSurface) {
		long pending = this.lastDxgiDoneFenceValue;
		if (dxgiSurface != null && pending > 0L) {
			D3D12Fence d3dFence = ((D3D12GpuSurfaceAccessor) dxgiSurface).silicene$getFence();
			if (d3dFence != null) {
				d3dFence.waitValue(pending);
			}
			this.lastDxgiDoneFenceValue = 0L;
		}
	}

	public Outcome renderAndPresentDxgi(FrameContext ctx, D3D12GpuSurface dxgiSurf) {
		D3D12GpuSurfaceAccessor acc = (D3D12GpuSurfaceAccessor) dxgiSurf;
		DXGISwapchain3 swapchain = acc.silicene$getSwapchain();
		LongList importedImages = acc.silicene$getVkImportedImages();
		List<D3D12Resource> swapImages = acc.silicene$getDxgiSwapchainImages();
		List<D3D12Resource> blitTargets = acc.silicene$getD3dBlitTargets();
		int swapW = acc.silicene$getSwapchainWidth();
		int swapH = acc.silicene$getSwapchainHeight();
		long vkImportedSem = acc.silicene$getVkImportedSemaphore();
		D3D12CommandQueue d3dQueue = acc.silicene$getCommandQueue();
		D3D12Fence d3dFence = acc.silicene$getFence();

		if (swapchain == null
				|| importedImages == null
				|| importedImages.isEmpty()
				|| swapImages == null
				|| swapImages.isEmpty()
				|| blitTargets == null
				|| blitTargets.isEmpty()
				|| swapW <= 0
				|| swapH <= 0
				|| vkImportedSem == 0L
				|| d3dQueue == null
				|| d3dFence == null) {
			return Outcome.NO_SLOT_OR_BUSY;
		}

		VulkanDevice dev = ctx.device();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long t0 = System.nanoTime();
			int waitRes = VK10.vkWaitForFences(dev.vkDevice(), ctx.frameFence(), true, Long.MAX_VALUE);
			if (waitRes != VK10.VK_SUCCESS) {
				if (waitRes == VK10.VK_ERROR_DEVICE_LOST) {
					this.inFlightSlots.releaseFrameSlot(ctx.frameSlot(), ctx.mailbox());
				}
				checkVk(waitRes, "vkWaitForFences(dxgi)");
			}
			this.inFlightSlots.releaseFrameSlot(ctx.frameSlot(), ctx.mailbox());
			long tVk = System.nanoTime();
			long prevD3dDone = this.lastDxgiDoneFenceValue;
			if (prevD3dDone > 0L) {
				d3dFence.waitValue(prevD3dDone);
			}
			long t1 = System.nanoTime();

			int backBufIdx = swapchain.currentBackBufferIndex();
			int importedIdx = backBufIdx % importedImages.size();
			long vkImportedImg = importedImages.getLong(importedIdx);

			int[] slotPair = new int[2];
			if (!ctx.mailbox()
					.acquireLatestPair(
							val -> RenderPearlBridge.queryTimelineCounter(dev, ctx.timelineSemaphore()) >= val,
							slotPair)) {
				ctx.telemetry().recordNoSlotHit();
				return Outcome.NO_SLOT_OR_BUSY;
			}
			int slotIndex = slotPair[0];
			int historySlotIndex = slotPair[1];
			boolean submitted = false;

			try {
				FrameMailbox.Slot slot = ctx.mailbox().getSlot(slotIndex);
				FrameMailbox.Slot historySlot =
						historySlotIndex >= 0 ? ctx.mailbox().getSlot(historySlotIndex) : null;
				CameraPose renderPose = slot.renderPose;
				CameraPose presentPose = resolvePresentPose(ctx, renderPose);
				if (renderPose == null || presentPose == null || slot.worldImageView == 0L) {
					return Outcome.NO_SLOT_OR_BUSY;
				}

				VK10.vkResetFences(dev.vkDevice(), ctx.frameFence());
				VK10.vkResetCommandBuffer(ctx.cmdBuf(), 0);
				VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
						.sType$Default()
						.flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
				VK10.vkBeginCommandBuffer(ctx.cmdBuf(), beginInfo);

				int copyW = Math.min(slot.width, swapW);
				int copyH = Math.min(slot.height, swapH);
				int f = ctx.frameSlot();

				boolean used6Dof = dispatchReprojection(
						ctx,
						dev,
						slot,
						historySlot,
						renderPose,
						presentPose,
						ctx.gpuPool().asyncOutputImageView(f),
						Reprojection6DofPipeline.FLAG_FLIP_Y_OUTPUT);

				recordCopyToSwapImage(
						ctx.cmdBuf(), stack, ctx.gpuPool().asyncOutputImage(f), vkImportedImg, copyW, copyH);
				recordReleaseToExternalQueue(
						ctx.cmdBuf(), stack, ctx.execQueue().queueFamilyIndex(), vkImportedImg);
				VK10.vkEndCommandBuffer(ctx.cmdBuf());

				long vkSignalVal = acc.silicene$getFenceValue() + 1L;
				acc.silicene$setFenceValue(vkSignalVal);

				VkTimelineSemaphoreSubmitInfo timelineInfo = VkTimelineSemaphoreSubmitInfo.calloc(stack)
						.sType$Default()
						.pSignalSemaphoreValues(stack.longs(vkSignalVal));

				VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack)
						.sType$Default()
						.pNext(timelineInfo.address())
						.waitSemaphoreCount(0)
						.pCommandBuffers(stack.pointers(ctx.cmdBuf().address()))
						.pSignalSemaphores(stack.longs(vkImportedSem));

				long t3 = System.nanoTime();
				submitVulkan(ctx, submitInfo, "vkQueueSubmit(dxgi)");
				submitted = true;
				this.inFlightSlots.recordSubmitted(ctx.frameSlot(), slotIndex, historySlotIndex);

				int waitHr = d3dQueue.wait(d3dFence, vkSignalVal);
				if (waitHr < 0) {
					throw new IllegalStateException(
							"D3D12CommandQueue.wait failed: HRESULT=0x" + Integer.toHexString(waitHr));
				}

				if (acc.silicene$isBlitModeActive()) {
					List<D3D12CommandAllocator> allocators = acc.silicene$getAllocators();
					D3D12GraphicsCommandList cmdList = acc.silicene$getCommandList();
					if (allocators != null && backBufIdx < allocators.size() && cmdList != null) {
						D3D12CommandAllocator allocator = allocators.get(backBufIdx);
						allocator.reset();
						cmdList.reset(allocator);
						cmdList.copyResource(swapImages.get(backBufIdx), blitTargets.get(importedIdx));
						cmdList.end();
						d3dQueue.executeCommandList(cmdList);
					}
				}

				long d3dDoneVal = acc.silicene$getFenceValue() + 1L;
				acc.silicene$setFenceValue(d3dDoneVal);
				int sigHr = d3dQueue.signal(d3dFence, d3dDoneVal);
				if (sigHr < 0) {
					throw new IllegalStateException(
							"D3D12CommandQueue.signal failed: HRESULT=0x" + Integer.toHexString(sigHr));
				}
				this.lastDxgiDoneFenceValue = d3dDoneVal;
				long t4 = System.nanoTime();

				int presentHr = presentDxgiSwapchain(swapchain, acc.silicene$getMode());
				long t5 = System.nanoTime();

				ctx.telemetry().recordTimings(tVk - t0, t1 - tVk, 0L, t4 - t3, t5 - t4);
				ctx.telemetry().recordPresentedFrame(renderPose, presentPose, slot, t5, ctx.guiOpen(), used6Dof);

				if (presentHr < 0) {
					Silicene.LOGGER.warn(
							"DXGI Present returned error HRESULT=0x{}; requesting reset.",
							Integer.toHexString(presentHr));
					return Outcome.NEEDS_RESET;
				}
				return Outcome.PRESENTED;
			} finally {
				if (!submitted) {
					ctx.mailbox().releaseReadPair(slotIndex, historySlotIndex);
				}
			}
		}
	}

	public Outcome renderAndPresentVulkanWsi(FrameContext ctx, VulkanGpuSurface surf) {
		VulkanGpuSurfaceAccessor surfAcc = (VulkanGpuSurfaceAccessor) surf;
		long swapchain = surfAcc.silicene$getSwapchain();
		int swapW = surfAcc.silicene$getSwapchainWidth();
		int swapH = surfAcc.silicene$getSwapchainHeight();
		int swapFormat = surfAcc.silicene$getSwapchainImageFormat();
		LongList swapImages = surfAcc.silicene$getSwapchainImages();
		VkQueue presentQueue = surfAcc.silicene$getPresentQueue();
		long[] finishedSemaphores = ctx.renderFinishedSemaphores();
		if (swapchain == 0L
				|| swapW <= 0
				|| swapH <= 0
				|| swapImages == null
				|| swapImages.isEmpty()
				|| finishedSemaphores == null
				|| finishedSemaphores.length != swapImages.size()
				|| surfAcc.silicene$isSwapchainOutOfDate()) {
			return Outcome.NEEDS_RESET;
		}

		VulkanDevice dev = ctx.device();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long t0 = System.nanoTime();
			int waitRes = VK10.vkWaitForFences(dev.vkDevice(), ctx.frameFence(), true, Long.MAX_VALUE);
			if (waitRes != VK10.VK_SUCCESS) {
				if (waitRes == VK10.VK_ERROR_DEVICE_LOST) {
					this.inFlightSlots.releaseFrameSlot(ctx.frameSlot(), ctx.mailbox());
				}
				checkVk(waitRes, "vkWaitForFences(wsi)");
			}
			this.inFlightSlots.releaseFrameSlot(ctx.frameSlot(), ctx.mailbox());
			long t1 = System.nanoTime();

			VK10.vkResetFences(dev.vkDevice(), ctx.acquireFence());
			IntBuffer pImageIndex = stack.mallocInt(1);
			int acquireRes = KHRSwapchain.vkAcquireNextImageKHR(
					dev.vkDevice(),
					swapchain,
					ACQUIRE_TIMEOUT_NANOS,
					VK10.VK_NULL_HANDLE,
					ctx.acquireFence(),
					pImageIndex);
			if (acquireRes == VK10.VK_TIMEOUT || acquireRes == VK10.VK_NOT_READY) {
				return Outcome.NO_SLOT_OR_BUSY;
			}
			if (acquireRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
				return Outcome.NEEDS_RESET;
			}
			if (acquireRes != VK10.VK_SUCCESS && acquireRes != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				return Outcome.NO_SLOT_OR_BUSY;
			}

			VK10.vkWaitForFences(dev.vkDevice(), ctx.acquireFence(), true, Long.MAX_VALUE);
			long t2 = System.nanoTime();

			int imageIndex = pImageIndex.get(0);
			long finishedSemaphore = selectRenderFinishedSemaphore(finishedSemaphores, imageIndex);
			if (finishedSemaphore == VK10.VK_NULL_HANDLE) {
				return Outcome.NEEDS_RESET;
			}
			long swapImage = swapImages.getLong(imageIndex);

			int[] slotPair = new int[2];
			ctx.mailbox()
					.acquireLatestPair(
							val -> RenderPearlBridge.queryTimelineCounter(dev, ctx.timelineSemaphore()) >= val,
							slotPair);
			int slotIndex = slotPair[0];
			int historySlotIndex = slotPair[1];
			boolean submitted = false;
			try {
				VK10.vkResetFences(dev.vkDevice(), ctx.frameFence());
				VK10.vkResetCommandBuffer(ctx.cmdBuf(), 0);
				VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
						.sType$Default()
						.flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
				VK10.vkBeginCommandBuffer(ctx.cmdBuf(), beginInfo);

				FrameMailbox.Slot telemetrySlot = null;
				CameraPose telemetryRenderPose = null;
				CameraPose telemetryPresentPose = null;
				boolean telemetryUsed6Dof = false;

				if (slotIndex >= 0) {
					FrameMailbox.Slot slot = ctx.mailbox().getSlot(slotIndex);
					FrameMailbox.Slot historySlot =
							historySlotIndex >= 0 ? ctx.mailbox().getSlot(historySlotIndex) : null;
					CameraPose renderPose = slot.renderPose;
					CameraPose presentPose = resolvePresentPose(ctx, renderPose);
					telemetrySlot = slot;
					telemetryRenderPose = renderPose;
					telemetryPresentPose = presentPose;

					if (renderPose != null && presentPose != null && slot.worldImageView != 0L) {
						boolean swapRB = (swapFormat == VK10.VK_FORMAT_B8G8R8A8_UNORM
								|| swapFormat == VK10.VK_FORMAT_B8G8R8A8_SRGB);
						int extraFlags = Reprojection6DofPipeline.FLAG_FLIP_Y_OUTPUT
								| (swapRB ? Reprojection6DofPipeline.FLAG_SWAP_RB : 0);
						int copyW = Math.min(slot.width, swapW);
						int copyH = Math.min(slot.height, swapH);
						int f = ctx.frameSlot();

						telemetryUsed6Dof = dispatchReprojection(
								ctx,
								dev,
								slot,
								historySlot,
								renderPose,
								presentPose,
								ctx.gpuPool().asyncOutputImageView(f),
								extraFlags);

						recordCopyToSwapImage(
								ctx.cmdBuf(), stack, ctx.gpuPool().asyncOutputImage(f), swapImage, copyW, copyH);
						recordTransitionToPresent(
								ctx.cmdBuf(),
								stack,
								swapImage,
								VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
								VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
								VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
					} else {
						recordTransitionToPresent(
								ctx.cmdBuf(),
								stack,
								swapImage,
								VK10.VK_IMAGE_LAYOUT_UNDEFINED,
								VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
								0);
					}
				} else {
					recordTransitionToPresent(
							ctx.cmdBuf(),
							stack,
							swapImage,
							VK10.VK_IMAGE_LAYOUT_UNDEFINED,
							VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
							0);
				}

				VK10.vkEndCommandBuffer(ctx.cmdBuf());

				VkSubmitInfo submitInfo = VkSubmitInfo.calloc(stack)
						.sType$Default()
						.waitSemaphoreCount(0)
						.pCommandBuffers(stack.pointers(ctx.cmdBuf().address()))
						.pSignalSemaphores(stack.longs(finishedSemaphore));

				long t3 = System.nanoTime();
				submitVulkan(ctx, submitInfo, "vkQueueSubmit(wsi)");
				submitted = true;
				this.inFlightSlots.recordSubmitted(ctx.frameSlot(), slotIndex, historySlotIndex);
				long t4 = System.nanoTime();

				VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack)
						.sType$Default()
						.pWaitSemaphores(stack.longs(finishedSemaphore))
						.swapchainCount(1)
						.pSwapchains(stack.longs(swapchain))
						.pImageIndices(pImageIndex);

				VkQueue effectivePresentQueue =
						(ctx.usingDedicatedComputeQueue() && VulkanPriorityHelper.canComputeQueuePresent())
								? ctx.execQueue().vkQueue()
								: presentQueue;
				int presentRes = presentVulkanQueue(dev, effectivePresentQueue, presentInfo);
				long t5 = System.nanoTime();

				ctx.telemetry().recordTimings(t1 - t0, 0L, t2 - t1, t4 - t3, t5 - t4);
				ctx.telemetry()
						.recordPresentedFrame(
								telemetryRenderPose,
								telemetryPresentPose,
								telemetrySlot,
								t5,
								ctx.guiOpen(),
								telemetryUsed6Dof);

				if (presentRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
						|| presentRes == KHRSwapchain.VK_SUBOPTIMAL_KHR
						|| acquireRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
					return Outcome.NEEDS_RESET;
				}
				return Outcome.PRESENTED;
			} finally {
				if (!submitted) {
					ctx.mailbox().releaseReadPair(slotIndex, historySlotIndex);
				}
			}
		}
	}

	private static boolean dispatchReprojection(
			FrameContext ctx,
			VulkanDevice dev,
			FrameMailbox.Slot slot,
			FrameMailbox.Slot historySlot,
			CameraPose renderPose,
			CameraPose presentPose,
			long outputView,
			int extraFlags) {
		if (ctx.pipeline6Dof() == null
				|| !ctx.pipeline6Dof().isInitialized()
				|| !slot.hasDepth
				|| slot.worldDepthImageView == 0L
				|| !renderPose.has6DofMatrices()) {
			return false;
		}
		ctx.pipeline6Dof()
				.recordDispatchRaw(
						dev, ctx.cmdBuf(), slot, historySlot, outputView, renderPose, presentPose, extraFlags);
		return true;
	}

	private static CameraPose resolvePresentPose(FrameContext ctx, CameraPose renderPose) {
		if (ctx.guiOpen()) {
			return renderPose;
		}
		CameraPose presentPose = ctx.poseSampler().samplePresentPose();
		return presentPose != null ? presentPose : renderPose;
	}

	private static void submitVulkan(FrameContext ctx, VkSubmitInfo submitInfo, String label) {
		if (ctx.sharesGraphicsQueue()) {
			RenderPearlBridge.QUEUE_LOCK.lock();
			try {
				checkVk(VK10.vkQueueSubmit(ctx.execQueue().vkQueue(), submitInfo, ctx.frameFence()), label);
			} finally {
				RenderPearlBridge.QUEUE_LOCK.unlock();
			}
		} else {
			checkVk(VK10.vkQueueSubmit(ctx.execQueue().vkQueue(), submitInfo, ctx.frameFence()), label);
		}
	}

	private static int presentVulkanQueue(VulkanDevice dev, VkQueue presentQueue, VkPresentInfoKHR presentInfo) {
		boolean sharesGraphics =
				(presentQueue.address() == dev.graphicsQueue().vkQueue().address());
		if (sharesGraphics) {
			RenderPearlBridge.QUEUE_LOCK.lock();
			try {
				return KHRSwapchain.vkQueuePresentKHR(presentQueue, presentInfo);
			} finally {
				RenderPearlBridge.QUEUE_LOCK.unlock();
			}
		}
		return KHRSwapchain.vkQueuePresentKHR(presentQueue, presentInfo);
	}

	private static int presentDxgiSwapchain(DXGISwapchain3 swapchain, GpuSurface.PresentMode mode) {
		if (mode == GpuSurface.PresentMode.IMMEDIATE) {
			return swapchain.present(0, 512);
		}
		if (mode == GpuSurface.PresentMode.MAILBOX) {
			return swapchain.present(1, 4);
		}
		return swapchain.present(1, 0);
	}

	private static void recordCopyToSwapImage(
			VkCommandBuffer cmdBuf, MemoryStack stack, long srcOutputImage, long dstSwapImage, int copyW, int copyH) {
		VkImageMemoryBarrier.Buffer toTransferDst = VkImageMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
				.newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.image(dstSwapImage)
				.srcAccessMask(0)
				.dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
		toTransferDst
				.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
		VK10.vkCmdPipelineBarrier(
				cmdBuf,
				VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				0,
				null,
				null,
				toTransferDst);

		VkImageCopy.Buffer copy = VkImageCopy.calloc(1, stack);
		copy.srcSubresource()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.mipLevel(0)
				.baseArrayLayer(0)
				.layerCount(1);
		copy.dstSubresource()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.mipLevel(0)
				.baseArrayLayer(0)
				.layerCount(1);
		copy.extent().width(copyW).height(copyH).depth(1);

		VK10.vkCmdCopyImage(
				cmdBuf,
				srcOutputImage,
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				dstSwapImage,
				VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				copy);
	}

	private static void recordReleaseToExternalQueue(
			VkCommandBuffer cmdBuf, MemoryStack stack, int srcQueueFamilyIndex, long vkImportedImage) {
		VkImageMemoryBarrier.Buffer toExternal = VkImageMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
				.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
				.srcQueueFamilyIndex(srcQueueFamilyIndex)
				.dstQueueFamilyIndex(VK11.VK_QUEUE_FAMILY_EXTERNAL)
				.image(vkImportedImage)
				.srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
				.dstAccessMask(0);
		toExternal
				.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);

		VkMemoryBarrier.Buffer memBarrier = VkMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
				.dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);

		VK10.vkCmdPipelineBarrier(
				cmdBuf,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
				0,
				memBarrier,
				null,
				toExternal);
	}

	private static void recordTransitionToPresent(
			VkCommandBuffer cmdBuf,
			MemoryStack stack,
			long swapImage,
			int oldLayout,
			int srcStageMask,
			int srcAccessMask) {
		VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.oldLayout(oldLayout)
				.newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.image(swapImage)
				.srcAccessMask(srcAccessMask)
				.dstAccessMask(0);
		barrier.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
		VK10.vkCmdPipelineBarrier(
				cmdBuf, srcStageMask, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, null, null, barrier);
	}

	public static void checkVk(int result, String call) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(call + " failed: VkResult=" + result);
		}
	}
}
