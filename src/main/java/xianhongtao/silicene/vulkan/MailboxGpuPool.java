package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import xianhongtao.silicene.warp.FrameMailbox;

import java.nio.LongBuffer;

public final class MailboxGpuPool {
	public static final int ASYNC_OUTPUT_COUNT = 1;

	private int worldWidth;
	private int worldHeight;
	private int outputWidth;
	private int outputHeight;

	private final long[] asyncOutputImages = new long[ASYNC_OUTPUT_COUNT];
	private final long[] asyncOutputAllocations = new long[ASYNC_OUTPUT_COUNT];
	private final long[] asyncOutputImageViews = new long[ASYNC_OUTPUT_COUNT];

	public int worldWidth() {
		return this.worldWidth;
	}

	public int worldHeight() {
		return this.worldHeight;
	}

	public int outputWidth() {
		return this.outputWidth;
	}

	public int outputHeight() {
		return this.outputHeight;
	}

	public long asyncOutputImage(int frameIndex) {
		return this.asyncOutputImages[frameIndex % ASYNC_OUTPUT_COUNT];
	}

	public long asyncOutputImageView(int frameIndex) {
		return this.asyncOutputImageViews[frameIndex % ASYNC_OUTPUT_COUNT];
	}

	public boolean isInitialized() {
		return this.asyncOutputImages[0] != 0L && this.asyncOutputImageViews[0] != 0L;
	}

	public void ensureSize(
			VulkanDevice device,
			VulkanCommandEncoder encoder,
			FrameMailbox mailbox,
			int worldWidth,
			int worldHeight,
			int outputWidth,
			int outputHeight) {
		if (worldWidth <= 0 || worldHeight <= 0 || outputWidth <= 0 || outputHeight <= 0) {
			return;
		}
		if (isInitialized()
				&& this.worldWidth == worldWidth
				&& this.worldHeight == worldHeight
				&& this.outputWidth == outputWidth
				&& this.outputHeight == outputHeight) {
			return;
		}
		destroy(device, mailbox);

		this.worldWidth = worldWidth;
		this.worldHeight = worldHeight;
		this.outputWidth = outputWidth;
		this.outputHeight = outputHeight;

		int graphicsFamily = device.graphicsQueue().queueFamilyIndex();
		int computeFamily =
				device.computeQueue() != null ? device.computeQueue().queueFamilyIndex() : graphicsFamily;
		int[] sharedFamilies = (computeFamily != graphicsFamily) ? new int[] {graphicsFamily, computeFamily} : null;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkImageMemoryBarrier.Buffer barriers =
					VkImageMemoryBarrier.calloc(FrameMailbox.SLOT_COUNT * 4 + ASYNC_OUTPUT_COUNT, stack);
			int barrierIdx = 0;

			for (int i = 0; i < ASYNC_OUTPUT_COUNT; i++) {
				// Transitioned to GENERAL on graphicsQueue during init and written/copied on computeQueue.
				long[] out = createImage(
						device,
						stack,
						outputWidth,
						outputHeight,
						VK10.VK_FORMAT_R8G8B8A8_UNORM,
						VK10.VK_IMAGE_USAGE_STORAGE_BIT
								| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
								| VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
						sharedFamilies,
						"async_output_" + i);
				this.asyncOutputImages[i] = out[0];
				this.asyncOutputAllocations[i] = out[1];
				this.asyncOutputImageViews[i] = out[2];
				fillGeneralBarrier(barriers.get(barrierIdx++), this.asyncOutputImages[i]);
			}

			// Mailbox textures are written on graphicsFamily and sampled on computeFamily;
			// use VK_SHARING_MODE_CONCURRENT when the families differ to avoid cross-family UB.
			for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
				FrameMailbox.Slot slot = mailbox.getSlot(i);
				long[] world = createImage(
						device,
						stack,
						worldWidth,
						worldHeight,
						VK10.VK_FORMAT_R8G8B8A8_UNORM,
						VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
						sharedFamilies,
						"mailbox_world_" + i);
				slot.worldImage = world[0];
				slot.worldAllocation = world[1];
				slot.worldImageView = world[2];
				fillGeneralBarrier(barriers.get(barrierIdx++), slot.worldImage);

				long[] hud = createImage(
						device,
						stack,
						outputWidth,
						outputHeight,
						VK10.VK_FORMAT_R8G8B8A8_UNORM,
						VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
						sharedFamilies,
						"mailbox_hud_" + i);
				slot.hudImage = hud[0];
				slot.hudAllocation = hud[1];
				slot.hudImageView = hud[2];
				fillGeneralBarrier(barriers.get(barrierIdx++), slot.hudImage);

				long[] mask = createImage(
						device,
						stack,
						worldWidth,
						worldHeight,
						VK10.VK_FORMAT_R8_UINT,
						VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
						sharedFamilies,
						"mailbox_mask_" + i);
				slot.handMaskImage = mask[0];
				slot.handMaskAllocation = mask[1];
				slot.handMaskImageView = mask[2];
				fillGeneralBarrier(barriers.get(barrierIdx++), slot.handMaskImage);

				long[] depth = createImage(
						device,
						stack,
						worldWidth,
						worldHeight,
						VK10.VK_FORMAT_R32_SFLOAT,
						VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
						sharedFamilies,
						"mailbox_depth_" + i);
				slot.worldDepthImage = depth[0];
				slot.worldDepthAllocation = depth[1];
				slot.worldDepthImageView = depth[2];
				fillGeneralBarrier(barriers.get(barrierIdx++), slot.worldDepthImage);
			}

			VkCommandBuffer cmdBuf = encoder.allocateAndBeginTransientCommandBuffer();
			VK10.vkCmdPipelineBarrier(
					cmdBuf,
					VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
					VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
					0,
					null,
					null,
					barriers);
			VK10.vkEndCommandBuffer(cmdBuf);
			encoder.execute(cmdBuf);
		}
	}

	public void recordCopyWorldIntoSlot(
			VkCommandBuffer cmdBuf, long srcWorldVkImage, int width, int height, FrameMailbox.Slot dstSlot) {
		if (width <= 0 || height <= 0 || srcWorldVkImage == 0L || dstSlot.worldImage == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);
			VkImageCopy.Buffer region = makeCopyRegion(stack, width, height);
			VK10.vkCmdCopyImage(
					cmdBuf,
					srcWorldVkImage,
					VK10.VK_IMAGE_LAYOUT_GENERAL,
					dstSlot.worldImage,
					VK10.VK_IMAGE_LAYOUT_GENERAL,
					region);
			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);
		}
	}

	public void recordCopyOverlaysIntoSlot(
			VkCommandBuffer cmdBuf,
			OffscreenLayerTargets srcTargets,
			FrameMailbox.Slot dstSlot,
			boolean hasHud,
			boolean hasHandMask,
			boolean hasDepth) {
		int hudW = srcTargets.outputWidth();
		int hudH = srcTargets.outputHeight();
		int maskW = srcTargets.worldWidth();
		int maskH = srcTargets.worldHeight();
		if ((!hasHud && !hasHandMask && !hasDepth) || hudW <= 0 || hudH <= 0 || maskW <= 0 || maskH <= 0) {
			return;
		}
		long srcHud =
				hasHud ? RenderPearlBridge.getVkImage(srcTargets.hudTarget().getColorTexture()) : 0L;
		long srcMask = hasHandMask ? srcTargets.handMaskVkImage() : 0L;
		long srcDepth = hasDepth ? srcTargets.worldDepthVkImage() : 0L;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);
			if (hasHud && srcHud != 0L && dstSlot.hudImage != 0L) {
				VkImageCopy.Buffer hudRegion = makeCopyRegion(stack, hudW, hudH);
				VK10.vkCmdCopyImage(
						cmdBuf,
						srcHud,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						dstSlot.hudImage,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						hudRegion);
			}
			if (hasHandMask && srcMask != 0L && dstSlot.handMaskImage != 0L) {
				VkImageCopy.Buffer maskRegion = makeCopyRegion(stack, maskW, maskH);
				VK10.vkCmdCopyImage(
						cmdBuf,
						srcMask,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						dstSlot.handMaskImage,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						maskRegion);
			}
			if (hasDepth && srcDepth != 0L && dstSlot.worldDepthImage != 0L) {
				VkImageCopy.Buffer depthRegion = makeCopyRegion(stack, maskW, maskH);
				VK10.vkCmdCopyImage(
						cmdBuf,
						srcDepth,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						dstSlot.worldDepthImage,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						depthRegion);
			}
			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);
		}
	}

	private static VkImageCopy.Buffer makeCopyRegion(MemoryStack stack, int width, int height) {
		VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
		region.srcSubresource()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.mipLevel(0)
				.baseArrayLayer(0)
				.layerCount(1);
		region.dstSubresource()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.mipLevel(0)
				.baseArrayLayer(0)
				.layerCount(1);
		region.extent().width(width).height(height).depth(1);
		return region;
	}

	public void destroy(VulkanDevice device, FrameMailbox mailbox) {
		for (int i = 0; i < ASYNC_OUTPUT_COUNT; i++) {
			if (device != null) {
				destroyImage(
						device,
						this.asyncOutputImages[i],
						this.asyncOutputAllocations[i],
						this.asyncOutputImageViews[i]);
			}
			this.asyncOutputImages[i] = 0L;
			this.asyncOutputAllocations[i] = 0L;
			this.asyncOutputImageViews[i] = 0L;
		}

		for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
			FrameMailbox.Slot slot = mailbox.getSlot(i);
			if (device != null) {
				destroyImage(device, slot.worldImage, slot.worldAllocation, slot.worldImageView);
				destroyImage(device, slot.hudImage, slot.hudAllocation, slot.hudImageView);
				destroyImage(device, slot.handMaskImage, slot.handMaskAllocation, slot.handMaskImageView);
				destroyImage(device, slot.worldDepthImage, slot.worldDepthAllocation, slot.worldDepthImageView);
			}
			slot.worldImage = 0L;
			slot.worldAllocation = 0L;
			slot.worldImageView = 0L;
			slot.hudImage = 0L;
			slot.hudAllocation = 0L;
			slot.hudImageView = 0L;
			slot.handMaskImage = 0L;
			slot.handMaskAllocation = 0L;
			slot.handMaskImageView = 0L;
			slot.worldDepthImage = 0L;
			slot.worldDepthAllocation = 0L;
			slot.worldDepthImageView = 0L;
		}
		this.worldWidth = 0;
		this.worldHeight = 0;
		this.outputWidth = 0;
		this.outputHeight = 0;
	}

	private static void destroyImage(VulkanDevice device, long image, long allocation, long view) {
		if (view != 0L) {
			VK10.vkDestroyImageView(device.vkDevice(), view, null);
		}
		if (image != 0L) {
			Vma.vmaDestroyImage(device.vma(), image, allocation);
		}
	}

	private static long[] createImage(
			VulkanDevice device,
			MemoryStack stack,
			int width,
			int height,
			int vkFormat,
			int usage,
			int[] sharedQueueFamilies,
			String label) {
		VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack)
				.sType$Default()
				.imageType(VK10.VK_IMAGE_TYPE_2D)
				.format(vkFormat)
				.mipLevels(1)
				.arrayLayers(1)
				.samples(VK10.VK_SAMPLE_COUNT_1_BIT)
				.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
				.usage(usage)
				.initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
		if (sharedQueueFamilies != null && sharedQueueFamilies.length >= 2) {
			imageInfo.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(stack.ints(sharedQueueFamilies));
		} else {
			imageInfo.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
		}
		imageInfo.extent().width(width).height(height).depth(1);

		VmaAllocationCreateInfo allocInfo =
				VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);

		LongBuffer pImage = stack.mallocLong(1);
		PointerBuffer pAlloc = stack.mallocPointer(1);
		int res = Vma.vmaCreateImage(device.vma(), imageInfo, allocInfo, pImage, pAlloc, null);
		if (res != VK10.VK_SUCCESS) {
			throw new IllegalStateException("vmaCreateImage failed for " + label + ": VkResult=" + res);
		}
		long image = pImage.get(0);
		long allocation = pAlloc.get(0);

		VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
				.sType$Default()
				.image(image)
				.viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
				.format(vkFormat);
		viewInfo.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);

		LongBuffer pView = stack.mallocLong(1);
		int viewRes = VK10.vkCreateImageView(device.vkDevice(), viewInfo, null, pView);
		if (viewRes != VK10.VK_SUCCESS) {
			throw new IllegalStateException("vkCreateImageView failed for " + label + ": VkResult=" + viewRes);
		}
		return new long[] {image, allocation, pView.get(0)};
	}

	private static void fillGeneralBarrier(VkImageMemoryBarrier barrier, long image) {
		barrier.sType$Default()
				.oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
				.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.image(image)
				.srcAccessMask(0)
				.dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT
						| VK10.VK_ACCESS_SHADER_WRITE_BIT
						| VK10.VK_ACCESS_TRANSFER_READ_BIT
						| VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
		barrier.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
	}
}
