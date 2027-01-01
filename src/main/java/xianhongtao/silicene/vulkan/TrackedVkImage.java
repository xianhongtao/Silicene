package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier;

import java.util.List;

/**
 * Wraps an owned or externally managed Vulkan 2D color image and tracks its current layout,
 * pipeline stage, and access masks so callers declare intent via {@link Usage} instead of
 * hand-writing {@link VkImageMemoryBarrier} structs.
 */
public final class TrackedVkImage {
	public enum Usage {
		GENERAL_COMPUTE_READ(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT,
				false),
		GENERAL_COMPUTE_WRITE(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_WRITE_BIT,
				true),
		GENERAL_COMPUTE_READ_WRITE(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT,
				true),
		GENERAL_TRANSFER_SRC(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_ACCESS_TRANSFER_READ_BIT,
				false),
		GENERAL_TRANSFER_DST(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				true),
		TRANSFER_DST(
				VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				true),
		PRESENT_SRC(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, false);

		final int layout;
		final int stageMask;
		final int accessMask;
		final boolean write;

		Usage(int layout, int stageMask, int accessMask, boolean write) {
			this.layout = layout;
			this.stageMask = stageMask;
			this.accessMask = accessMask;
			this.write = write;
		}
	}

	public record BarrierPlan(
			boolean needed, int oldLayout, int newLayout, int srcStage, int dstStage, int srcAccess, int dstAccess) {}

	private long image;
	private long allocation;
	private long imageView;
	private final int width;
	private final int height;
	private final int vkFormat;
	private final boolean owned;

	private int currentLayout;
	private int lastStageMask;
	private int lastAccessMask;
	private boolean lastWasWrite;

	private TrackedVkImage(
			long image,
			long allocation,
			long imageView,
			int width,
			int height,
			int vkFormat,
			boolean owned,
			int initialLayout) {
		this.image = image;
		this.allocation = allocation;
		this.imageView = imageView;
		this.width = width;
		this.height = height;
		this.vkFormat = vkFormat;
		this.owned = owned;
		this.currentLayout = initialLayout;
		this.lastStageMask = VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
		this.lastAccessMask = 0;
		this.lastWasWrite = false;
	}

	public static TrackedVkImage createOwned(
			VulkanDevice device,
			MemoryStack stack,
			int width,
			int height,
			int vkFormat,
			int usage,
			int[] sharedQueueFamilies,
			String label) {
		long[] handles = VkComputeHelper.createImage2D(
				device, stack, width, height, vkFormat, usage, sharedQueueFamilies, label);
		return new TrackedVkImage(
				handles[0], handles[1], handles[2], width, height, vkFormat, true, VK10.VK_IMAGE_LAYOUT_UNDEFINED);
	}

	public static TrackedVkImage wrapExternal(long image, long imageView, int width, int height, int initialLayout) {
		return new TrackedVkImage(image, 0L, imageView, width, height, 0, false, initialLayout);
	}

	public long image() {
		return this.image;
	}

	public long imageView() {
		return this.imageView;
	}

	public int width() {
		return this.width;
	}

	public int height() {
		return this.height;
	}

	public int vkFormat() {
		return this.vkFormat;
	}

	public int currentLayout() {
		return this.currentLayout;
	}

	public boolean isValid() {
		return this.image != 0L;
	}

	/**
	 * Marks the image as already transitioned externally (e.g. via a batched init barrier).
	 */
	public void assumeState(int layout, int stageMask, int accessMask, boolean wasWrite) {
		this.currentLayout = layout;
		this.lastStageMask = stageMask;
		this.lastAccessMask = accessMask;
		this.lastWasWrite = wasWrite;
	}

	/**
	 * Computes the exact Vulkan barrier required to transition this image to {@code target}
	 * without mutating state.
	 */
	public BarrierPlan planTransition(Usage target) {
		boolean sameLayout = (this.currentLayout == target.layout);
		boolean readAfterSameRead = !this.lastWasWrite
				&& !target.write
				&& (this.lastStageMask & target.stageMask) == target.stageMask
				&& (this.lastAccessMask & target.accessMask) == target.accessMask;
		if (sameLayout && readAfterSameRead) {
			return new BarrierPlan(
					false,
					this.currentLayout,
					target.layout,
					this.lastStageMask,
					target.stageMask,
					this.lastAccessMask,
					target.accessMask);
		}
		int srcStage = this.lastStageMask != 0 ? this.lastStageMask : VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
		int srcAccess = this.lastWasWrite ? this.lastAccessMask : 0;
		return new BarrierPlan(
				true, this.currentLayout, target.layout, srcStage, target.stageMask, srcAccess, target.accessMask);
	}

	/**
	 * Records a {@link VK10#vkCmdPipelineBarrier} when needed and updates the tracked state.
	 */
	public void transition(VkCommandBuffer cmdBuf, MemoryStack stack, Usage target) {
		BarrierPlan plan = planTransition(target);
		if (!plan.needed()) {
			return;
		}
		VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.oldLayout(plan.oldLayout())
				.newLayout(plan.newLayout())
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.image(this.image)
				.srcAccessMask(plan.srcAccess())
				.dstAccessMask(plan.dstAccess());
		barrier.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
		VK10.vkCmdPipelineBarrier(cmdBuf, plan.srcStage(), plan.dstStage(), 0, null, null, barrier);
		this.currentLayout = target.layout;
		this.lastStageMask = target.stageMask;
		this.lastAccessMask = target.accessMask;
		this.lastWasWrite = target.write;
	}

	/**
	 * Releases an imported external image (e.g. DXGI shared swapchain resource) from
	 * {@code srcQueueFamilyIndex} to {@link VK11#VK_QUEUE_FAMILY_EXTERNAL} in {@code GENERAL} layout.
	 */
	public void releaseToExternalQueue(VkCommandBuffer cmdBuf, MemoryStack stack, int srcQueueFamilyIndex) {
		int srcStage = this.lastStageMask != 0 ? this.lastStageMask : VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
		int srcAccess = this.lastWasWrite ? this.lastAccessMask : VK10.VK_ACCESS_TRANSFER_WRITE_BIT;

		VkImageMemoryBarrier.Buffer toExternal = VkImageMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.oldLayout(this.currentLayout)
				.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
				.srcQueueFamilyIndex(srcQueueFamilyIndex)
				.dstQueueFamilyIndex(VK11.VK_QUEUE_FAMILY_EXTERNAL)
				.image(this.image)
				.srcAccessMask(srcAccess)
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
				.srcAccessMask(srcAccess)
				.dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);

		VK10.vkCmdPipelineBarrier(
				cmdBuf, srcStage, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, memBarrier, null, toExternal);

		this.currentLayout = VK10.VK_IMAGE_LAYOUT_GENERAL;
		this.lastStageMask = VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
		this.lastAccessMask = 0;
		this.lastWasWrite = false;
	}

	/**
	 * Records a single batched {@code UNDEFINED -> GENERAL} pipeline barrier for multiple newly
	 * allocated images and updates their tracked state.
	 */
	public static void transitionBatchToGeneral(
			VkCommandBuffer cmdBuf,
			MemoryStack stack,
			List<TrackedVkImage> images,
			int dstStageMask,
			int dstAccessMask) {
		if (images == null || images.isEmpty()) {
			return;
		}
		VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(images.size(), stack);
		for (int i = 0; i < images.size(); i++) {
			TrackedVkImage img = images.get(i);
			VkImageMemoryBarrier b = barriers.get(i)
					.sType$Default()
					.oldLayout(img.currentLayout)
					.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
					.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.image(img.image)
					.srcAccessMask(0)
					.dstAccessMask(dstAccessMask);
			b.subresourceRange()
					.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
					.baseMipLevel(0)
					.levelCount(1)
					.baseArrayLayer(0)
					.layerCount(1);
			img.assumeState(VK10.VK_IMAGE_LAYOUT_GENERAL, dstStageMask, dstAccessMask, false);
		}
		VK10.vkCmdPipelineBarrier(
				cmdBuf, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, dstStageMask, 0, null, null, barriers);
	}

	public void destroy(VulkanDevice device) {
		if (this.owned && device != null) {
			VkComputeHelper.destroyImage(device, this.image, this.allocation, this.imageView);
		}
		clearHandlesOnly();
	}

	public void clearHandlesOnly() {
		this.image = 0L;
		this.allocation = 0L;
		this.imageView = 0L;
		this.currentLayout = VK10.VK_IMAGE_LAYOUT_UNDEFINED;
		this.lastStageMask = VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
		this.lastAccessMask = 0;
		this.lastWasWrite = false;
	}
}
