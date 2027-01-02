package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo;
import xianhongtao.silicene.Silicene;

import java.nio.IntBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * Serializes Vulkan queue submissions and presentations under {@link RenderPearlBridge#QUEUE_LOCK}
 * when sharing the graphics queue, and enforces a circuit-breaker on {@link VK10#VK_ERROR_DEVICE_LOST}
 * so callers never hammer a lost GPU device.
 */
public final class SerializedQueue {
	public static final class DeviceLostException extends IllegalStateException {
		public DeviceLostException(String message) {
			super(message);
		}
	}

	private final VulkanQueue execQueue;
	private final boolean dedicatedCompute;
	private final boolean sharesGraphicsQueue;
	private final ReentrantLock sharedLock;
	private final AtomicBoolean deviceLost = new AtomicBoolean(false);

	public SerializedQueue(
			VulkanQueue execQueue, boolean dedicatedCompute, boolean sharesGraphicsQueue, ReentrantLock sharedLock) {
		this.execQueue = execQueue;
		this.dedicatedCompute = dedicatedCompute;
		this.sharesGraphicsQueue = sharesGraphicsQueue;
		this.sharedLock = Objects.requireNonNull(sharedLock, "sharedLock");
	}

	public static SerializedQueue selectForDevice(VulkanDevice device) {
		VulkanQueue graphics = device.graphicsQueue();
		VulkanQueue compute = device.computeQueue();
		boolean distinctCompute = compute != null
				&& compute.vkQueue().address() != graphics.vkQueue().address();
		if (distinctCompute) {
			return new SerializedQueue(compute, true, false, RenderPearlBridge.QUEUE_LOCK);
		}
		return new SerializedQueue(graphics, false, true, RenderPearlBridge.QUEUE_LOCK);
	}

	public VulkanQueue execQueue() {
		return this.execQueue;
	}

	public int queueFamilyIndex() {
		return this.execQueue.queueFamilyIndex();
	}

	public boolean isDedicatedCompute() {
		return this.dedicatedCompute;
	}

	public boolean sharesGraphicsQueue() {
		return this.sharesGraphicsQueue;
	}

	public boolean isDeviceLost() {
		return this.deviceLost.get();
	}

	public void tripDeviceLost(String context) {
		if (this.deviceLost.compareAndSet(false, true)) {
			Silicene.LOGGER.error(
					"Vulkan VK_ERROR_DEVICE_LOST detected during {}; tripping async queue circuit-breaker.", context);
		}
	}

	public void resetDeviceLost() {
		this.deviceLost.set(false);
	}

	public void submit(VkSubmitInfo submitInfo, long fence, String label) {
		executeSubmit(
				this.sharesGraphicsQueue, () -> VK10.vkQueueSubmit(this.execQueue.vkQueue(), submitInfo, fence), label);
	}

	public int acquireNextImage(
			VulkanDevice dev, long swapchain, long timeoutNanos, long semaphore, long fence, IntBuffer pImageIndex) {
		return executeAcquire(() -> KHRSwapchain.vkAcquireNextImageKHR(
				dev.vkDevice(), swapchain, timeoutNanos, semaphore, fence, pImageIndex));
	}

	public int present(VulkanDevice dev, VkQueue presentQueue, VkPresentInfoKHR presentInfo) {
		boolean sharesGraphics =
				presentQueue.address() == dev.graphicsQueue().vkQueue().address();
		return executePresent(sharesGraphics, () -> KHRSwapchain.vkQueuePresentKHR(presentQueue, presentInfo));
	}

	/**
	 * Executes a queue submit operation with conditional locking and device-lost circuit-breaking.
	 * Package-private for unit testing without a live Vulkan driver.
	 */
	void executeSubmit(boolean lockRequired, IntSupplier submitOp, String label) {
		if (this.deviceLost.get()) {
			throw new DeviceLostException(label + " aborted: Vulkan device is already lost");
		}
		int result;
		if (lockRequired) {
			this.sharedLock.lock();
			try {
				result = submitOp.getAsInt();
			} finally {
				this.sharedLock.unlock();
			}
		} else {
			result = submitOp.getAsInt();
		}
		if (result == VK10.VK_ERROR_DEVICE_LOST) {
			tripDeviceLost(label);
			throw new DeviceLostException(label + " failed: VK_ERROR_DEVICE_LOST");
		}
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(label + " failed: VkResult=" + result);
		}
	}

	/**
	 * Executes a queue present operation with conditional locking and device-lost circuit-breaking.
	 * Package-private for unit testing without a live Vulkan driver.
	 */
	int executeAcquire(IntSupplier acquireOp) {
		if (this.deviceLost.get()) {
			throw new DeviceLostException("vkAcquireNextImageKHR aborted: Vulkan device is already lost");
		}
		int result = acquireOp.getAsInt();
		if (result == VK10.VK_ERROR_DEVICE_LOST) {
			tripDeviceLost("vkAcquireNextImageKHR");
			throw new DeviceLostException("vkAcquireNextImageKHR failed: VK_ERROR_DEVICE_LOST");
		}
		return result;
	}

	int executePresent(boolean lockRequired, IntSupplier presentOp) {
		if (this.deviceLost.get()) {
			throw new DeviceLostException("vkQueuePresentKHR aborted: Vulkan device is already lost");
		}
		int result;
		if (lockRequired) {
			this.sharedLock.lock();
			try {
				result = presentOp.getAsInt();
			} finally {
				this.sharedLock.unlock();
			}
		} else {
			result = presentOp.getAsInt();
		}
		if (result == VK10.VK_ERROR_DEVICE_LOST) {
			tripDeviceLost("vkQueuePresentKHR");
			throw new DeviceLostException("vkQueuePresentKHR failed: VK_ERROR_DEVICE_LOST");
		}
		return result;
	}
}
