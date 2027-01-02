package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.warp.FrameMailbox;

import java.nio.LongBuffer;

/**
 * Owns per-in-flight-frame Vulkan command buffers and fences and enforces the invariant that a
 * frame's {@link VkCommandBuffer} cannot be accessed until its previous submission fence has
 * completed and its prior {@link FrameMailbox} read pair has been released.
 */
public final class FrameSlotRing {
	private final int framesInFlight;
	private final AsyncSwapchainPresenter.InFlightSlotTracker inFlightSlots;
	private final VkCommandBuffer[] commandBuffers;
	private final long[] frameFences;
	private final long[] acquireFences;

	private long commandPool;
	private int nextSlotIndex;

	public FrameSlotRing(int framesInFlight) {
		if (framesInFlight <= 0) {
			throw new IllegalArgumentException("framesInFlight must be positive: " + framesInFlight);
		}
		this.framesInFlight = framesInFlight;
		this.inFlightSlots = new AsyncSwapchainPresenter.InFlightSlotTracker(framesInFlight);
		this.commandBuffers = new VkCommandBuffer[framesInFlight];
		this.frameFences = new long[framesInFlight];
		this.acquireFences = new long[framesInFlight];
	}

	public int framesInFlight() {
		return this.framesInFlight;
	}

	public boolean isInitialized() {
		return this.commandPool != 0L;
	}

	public int peekNextSlotIndex() {
		return this.nextSlotIndex;
	}

	public boolean hasInFlightSlot(int frameSlot) {
		return this.inFlightSlots.hasInFlight(frameSlot);
	}

	public void init(VulkanDevice device, int queueFamilyIndex) {
		if (this.commandPool != 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
					.sType$Default()
					.queueFamilyIndex(queueFamilyIndex)
					.flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT);
			LongBuffer pPool = stack.mallocLong(1);
			AsyncSwapchainPresenter.checkVk(
					VK10.vkCreateCommandPool(device.vkDevice(), poolInfo, null, pPool), "vkCreateCommandPool");
			this.commandPool = pPool.get(0);

			VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack)
					.sType$Default()
					.commandPool(this.commandPool)
					.level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
					.commandBufferCount(this.framesInFlight);
			PointerBuffer pCmd = stack.mallocPointer(this.framesInFlight);
			AsyncSwapchainPresenter.checkVk(
					VK10.vkAllocateCommandBuffers(device.vkDevice(), allocInfo, pCmd), "vkAllocateCommandBuffers");

			VkFenceCreateInfo signaledFence =
					VkFenceCreateInfo.calloc(stack).sType$Default().flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
			VkFenceCreateInfo unsignaledFence =
					VkFenceCreateInfo.calloc(stack).sType$Default().flags(0);
			LongBuffer pHandle = stack.mallocLong(1);

			for (int i = 0; i < this.framesInFlight; i++) {
				this.commandBuffers[i] = new VkCommandBuffer(pCmd.get(i), device.vkDevice());
				AsyncSwapchainPresenter.checkVk(
						VK10.vkCreateFence(device.vkDevice(), signaledFence, null, pHandle), "vkCreateFence(submit)");
				this.frameFences[i] = pHandle.get(0);
				AsyncSwapchainPresenter.checkVk(
						VK10.vkCreateFence(device.vkDevice(), unsignaledFence, null, pHandle),
						"vkCreateFence(acquire)");
				this.acquireFences[i] = pHandle.get(0);
			}
			this.nextSlotIndex = 0;
		}
	}

	/**
	 * Advances the ring, waits for the slot's previous GPU submission to complete, releases any
	 * prior in-flight mailbox read pair, and returns an {@link ActiveFrame} scoped handle.
	 */
	public ActiveFrame acquireNext(VulkanDevice device, FrameMailbox mailbox, SerializedQueue queue, String waitLabel) {
		int slot = this.nextSlotIndex;
		this.nextSlotIndex = (this.nextSlotIndex + 1) % this.framesInFlight;
		long fence = this.frameFences[slot];
		int waitRes = VK10.vkWaitForFences(device.vkDevice(), fence, true, Long.MAX_VALUE);
		if (waitRes != VK10.VK_SUCCESS) {
			if (waitRes == VK10.VK_ERROR_DEVICE_LOST) {
				this.inFlightSlots.releaseFrameSlot(slot, mailbox);
				if (queue != null) {
					queue.tripDeviceLost(waitLabel);
				}
				throw new SerializedQueue.DeviceLostException(waitLabel + " failed: VK_ERROR_DEVICE_LOST");
			}
			AsyncSwapchainPresenter.checkVk(waitRes, waitLabel);
		}
		this.inFlightSlots.releaseFrameSlot(slot, mailbox);
		return new ActiveFrame(
				this.inFlightSlots, mailbox, device, slot, this.commandBuffers[slot], fence, this.acquireFences[slot]);
	}

	/**
	 * Package-private factory for unit testing {@link ActiveFrame} auto-release invariants
	 * without a live Vulkan device.
	 */
	ActiveFrame acquireSyntheticForTest(int slot, FrameMailbox mailbox) {
		this.inFlightSlots.releaseFrameSlot(slot, mailbox);
		return new ActiveFrame(this.inFlightSlots, mailbox, null, slot, null, 0L, 0L);
	}

	static boolean isFenceWaitDrained(int vkResult) {
		return vkResult == VK10.VK_SUCCESS || vkResult == VK10.VK_ERROR_DEVICE_LOST;
	}

	public boolean drainAll(VulkanDevice device, FrameMailbox mailbox, long timeoutNanos) {
		if (device == null) {
			this.inFlightSlots.releaseAll(mailbox);
			return true;
		}
		for (int i = 0; i < this.framesInFlight; i++) {
			long fence = this.frameFences[i];
			if (fence == 0L) {
				this.inFlightSlots.releaseFrameSlot(i, mailbox);
				continue;
			}
			int waitRes = VK10.vkWaitForFences(device.vkDevice(), fence, true, timeoutNanos);
			if (waitRes == VK10.VK_SUCCESS) {
				this.inFlightSlots.releaseFrameSlot(i, mailbox);
			} else if (waitRes == VK10.VK_TIMEOUT) {
				Silicene.LOGGER.warn(
						"Timed out after {} ms waiting for async reprojection frame fence {} during drain; aborting drain.",
						timeoutNanos / 1_000_000L,
						i);
				return false;
			} else if (waitRes == VK10.VK_ERROR_DEVICE_LOST) {
				Silicene.LOGGER.error(
						"Vulkan device lost while waiting for async reprojection frame fence {} during drain; aborting drain.",
						i);
				this.inFlightSlots.releaseAll(mailbox);
				return true;
			} else {
				Silicene.LOGGER.warn(
						"vkWaitForFences returned VkResult={} for frame fence {} during drain; aborting drain.",
						waitRes,
						i);
				return false;
			}
		}
		return true;
	}

	public void releaseAllInFlightSlots(FrameMailbox mailbox) {
		this.inFlightSlots.releaseAll(mailbox);
	}

	public void destroy(VulkanDevice device, FrameMailbox mailbox) {
		this.inFlightSlots.releaseAll(mailbox);
		if (device != null) {
			for (int i = 0; i < this.framesInFlight; i++) {
				if (this.frameFences[i] != 0L) {
					VK10.vkDestroyFence(device.vkDevice(), this.frameFences[i], null);
				}
				if (this.acquireFences[i] != 0L) {
					VK10.vkDestroyFence(device.vkDevice(), this.acquireFences[i], null);
				}
			}
			if (this.commandPool != 0L) {
				VK10.vkDestroyCommandPool(device.vkDevice(), this.commandPool, null);
			}
		}
		clearHandlesOnly();
	}

	/**
	 * Clears Java references without destroying native Vulkan handles (used when drain timed out
	 * so we avoid GPU use-after-free).
	 */
	public void clearHandlesOnly() {
		for (int i = 0; i < this.framesInFlight; i++) {
			this.frameFences[i] = 0L;
			this.acquireFences[i] = 0L;
			this.commandBuffers[i] = null;
		}
		this.commandPool = 0L;
		this.nextSlotIndex = 0;
	}

	/**
	 * Scoped handle to a single idle frame slot. Guarantees that any mailbox read pair attached
	 * to this frame is automatically released on {@link #close()} unless {@link #markSubmitted()}
	 * hands ownership over to the GPU fence lifecycle.
	 */
	public static final class ActiveFrame implements AutoCloseable {
		private final AsyncSwapchainPresenter.InFlightSlotTracker tracker;
		private final FrameMailbox mailbox;
		private final VulkanDevice device;
		private final int slotIndex;
		private final VkCommandBuffer commandBuffer;
		private final long frameFence;
		private final long acquireFence;

		private int currentMailboxSlot = -1;
		private int historyMailboxSlot = -1;
		private boolean submitted;
		private boolean closed;

		ActiveFrame(
				AsyncSwapchainPresenter.InFlightSlotTracker tracker,
				FrameMailbox mailbox,
				VulkanDevice device,
				int slotIndex,
				VkCommandBuffer commandBuffer,
				long frameFence,
				long acquireFence) {
			this.tracker = tracker;
			this.mailbox = mailbox;
			this.device = device;
			this.slotIndex = slotIndex;
			this.commandBuffer = commandBuffer;
			this.frameFence = frameFence;
			this.acquireFence = acquireFence;
		}

		public int slotIndex() {
			return this.slotIndex;
		}

		public VkCommandBuffer commandBuffer() {
			return this.commandBuffer;
		}

		public long frameFence() {
			return this.frameFence;
		}

		public long acquireFence() {
			return this.acquireFence;
		}

		public void beginOneTime(MemoryStack stack) {
			AsyncSwapchainPresenter.checkVk(
					VK10.vkResetCommandBuffer(this.commandBuffer, 0), "vkResetCommandBuffer");
			VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
					.sType$Default()
					.flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
			AsyncSwapchainPresenter.checkVk(
					VK10.vkBeginCommandBuffer(this.commandBuffer, beginInfo), "vkBeginCommandBuffer");
		}

		public void endOneTime() {
			AsyncSwapchainPresenter.checkVk(
					VK10.vkEndCommandBuffer(this.commandBuffer), "vkEndCommandBuffer");
		}

		public void submit(SerializedQueue queue, VkSubmitInfo submitInfo, String label) {
			if (queue.isDeviceLost()) {
				throw new SerializedQueue.DeviceLostException(label + " aborted: Vulkan device is already lost");
			}
			AsyncSwapchainPresenter.checkVk(
					VK10.vkResetFences(this.device.vkDevice(), this.frameFence), "vkResetFences(submit)");
			queue.submit(submitInfo, this.frameFence, label);
			markSubmitted();
		}

		public void attachMailboxPair(int currentSlot, int historySlot) {
			this.currentMailboxSlot = currentSlot;
			this.historyMailboxSlot = historySlot;
		}

		public void markSubmitted() {
			this.submitted = true;
			if (this.currentMailboxSlot >= 0 || this.historyMailboxSlot >= 0) {
				this.tracker.recordSubmitted(this.slotIndex, this.currentMailboxSlot, this.historyMailboxSlot);
			}
		}

		@Override
		public void close() {
			if (this.closed) {
				return;
			}
			this.closed = true;
			if (!this.submitted && this.mailbox != null) {
				if (this.currentMailboxSlot >= 0 || this.historyMailboxSlot >= 0) {
					this.mailbox.releaseReadPair(this.currentMailboxSlot, this.historyMailboxSlot);
				}
			}
		}
	}
}
