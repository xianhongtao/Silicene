package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import xianhongtao.silicene.warp.FrameMailbox;

public final class MailboxGpuPool {
	public static final int ASYNC_OUTPUT_COUNT = 1;

	private int worldWidth;
	private int worldHeight;
	private int outputWidth;
	private int outputHeight;

	private final TrackedVkImage[] asyncOutputs = new TrackedVkImage[ASYNC_OUTPUT_COUNT];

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

	public TrackedVkImage asyncOutput(int frameIndex) {
		return this.asyncOutputs[frameIndex % ASYNC_OUTPUT_COUNT];
	}

	public long asyncOutputImage(int frameIndex) {
		TrackedVkImage img = this.asyncOutputs[frameIndex % ASYNC_OUTPUT_COUNT];
		return img != null ? img.image() : 0L;
	}

	public long asyncOutputImageView(int frameIndex) {
		TrackedVkImage img = this.asyncOutputs[frameIndex % ASYNC_OUTPUT_COUNT];
		return img != null ? img.imageView() : 0L;
	}

	public boolean isInitialized() {
		TrackedVkImage first = this.asyncOutputs[0];
		return first != null && first.image() != 0L && first.imageView() != 0L;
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

			int mailboxAccess = VK10.VK_ACCESS_SHADER_READ_BIT
					| VK10.VK_ACCESS_SHADER_WRITE_BIT
					| VK10.VK_ACCESS_TRANSFER_READ_BIT
					| VK10.VK_ACCESS_TRANSFER_WRITE_BIT;

			for (int i = 0; i < ASYNC_OUTPUT_COUNT; i++) {
				// Transitioned to GENERAL on graphicsQueue during init and written/copied on computeQueue.
				TrackedVkImage out = TrackedVkImage.createOwned(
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
				this.asyncOutputs[i] = out;
				VkComputeHelper.fillGeneralBarrier(barriers.get(barrierIdx++), out.image(), mailboxAccess);
				out.assumeState(
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
						mailboxAccess,
						false);
			}

			// Mailbox textures are written on graphicsFamily and sampled on computeFamily;
			// use VK_SHARING_MODE_CONCURRENT when the families differ to avoid cross-family UB.
			for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
				FrameMailbox.Slot slot = mailbox.getSlot(i);
				long[] world = VkComputeHelper.createImage2D(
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
				VkComputeHelper.fillGeneralBarrier(barriers.get(barrierIdx++), slot.worldImage, mailboxAccess);

				long[] hud = VkComputeHelper.createImage2D(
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
				VkComputeHelper.fillGeneralBarrier(barriers.get(barrierIdx++), slot.hudImage, mailboxAccess);

				long[] mask = VkComputeHelper.createImage2D(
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
				VkComputeHelper.fillGeneralBarrier(barriers.get(barrierIdx++), slot.handMaskImage, mailboxAccess);

				long[] depth = VkComputeHelper.createImage2D(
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
				VkComputeHelper.fillGeneralBarrier(barriers.get(barrierIdx++), slot.worldDepthImage, mailboxAccess);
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
			VkImageCopy.Buffer region = VkComputeHelper.makeColorCopyRegion(stack, width, height);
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
				VkImageCopy.Buffer hudRegion = VkComputeHelper.makeColorCopyRegion(stack, hudW, hudH);
				VK10.vkCmdCopyImage(
						cmdBuf,
						srcHud,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						dstSlot.hudImage,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						hudRegion);
			}
			if (hasHandMask && srcMask != 0L && dstSlot.handMaskImage != 0L) {
				VkImageCopy.Buffer maskRegion = VkComputeHelper.makeColorCopyRegion(stack, maskW, maskH);
				VK10.vkCmdCopyImage(
						cmdBuf,
						srcMask,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						dstSlot.handMaskImage,
						VK10.VK_IMAGE_LAYOUT_GENERAL,
						maskRegion);
			}
			if (hasDepth && srcDepth != 0L && dstSlot.worldDepthImage != 0L) {
				VkImageCopy.Buffer depthRegion = VkComputeHelper.makeColorCopyRegion(stack, maskW, maskH);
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

	public void destroy(VulkanDevice device, FrameMailbox mailbox) {
		for (int i = 0; i < ASYNC_OUTPUT_COUNT; i++) {
			if (this.asyncOutputs[i] != null) {
				this.asyncOutputs[i].destroy(device);
				this.asyncOutputs[i] = null;
			}
		}

		for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
			FrameMailbox.Slot slot = mailbox.getSlot(i);
			if (device != null) {
				VkComputeHelper.destroyImage(device, slot.worldImage, slot.worldAllocation, slot.worldImageView);
				VkComputeHelper.destroyImage(device, slot.hudImage, slot.hudAllocation, slot.hudImageView);
				VkComputeHelper.destroyImage(
						device, slot.handMaskImage, slot.handMaskAllocation, slot.handMaskImageView);
				VkComputeHelper.destroyImage(
						device, slot.worldDepthImage, slot.worldDepthAllocation, slot.worldDepthImageView);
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
}
