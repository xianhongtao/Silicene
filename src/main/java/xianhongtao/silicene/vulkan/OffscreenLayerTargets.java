package xianhongtao.silicene.vulkan;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

import java.nio.LongBuffer;

public final class OffscreenLayerTargets {
	private int worldWidth;
	private int worldHeight;
	private int outputWidth;
	private int outputHeight;

	private TextureTarget worldCopyTarget;
	private TextureTarget hudTarget;
	private TextureTarget handTarget;
	private TextureTarget syncPresentTarget;

	private long outputImage;
	private long outputAllocation;
	private long outputImageView;

	private long handMaskImage;
	private long handMaskAllocation;
	private long handMaskImageView;

	private long worldDepthImage;
	private long worldDepthAllocation;
	private long worldDepthImageView;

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

	public TextureTarget worldCopyTarget() {
		return this.worldCopyTarget;
	}

	public TextureTarget hudTarget() {
		return this.hudTarget;
	}

	public TextureTarget handTarget() {
		return this.handTarget;
	}

	public TextureTarget syncPresentTarget() {
		return this.syncPresentTarget;
	}

	public long outputVkImage() {
		return this.outputImage;
	}

	public long outputVkImageView() {
		return this.outputImageView;
	}

	public long handMaskVkImage() {
		return this.handMaskImage;
	}

	public long handMaskVkImageView() {
		return this.handMaskImageView;
	}

	public long worldDepthVkImage() {
		return this.worldDepthImage;
	}

	public long worldDepthVkImageView() {
		return this.worldDepthImageView;
	}

	public boolean isInitialized() {
		return this.worldCopyTarget != null
				&& this.outputImage != 0L
				&& this.outputImageView != 0L
				&& this.handMaskImage != 0L
				&& this.handMaskImageView != 0L
				&& this.worldDepthImage != 0L
				&& this.worldDepthImageView != 0L;
	}

	public void ensureSize(
			VulkanDevice device,
			VulkanCommandEncoder encoder,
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
		destroy(device);

		this.worldWidth = worldWidth;
		this.worldHeight = worldHeight;
		this.outputWidth = outputWidth;
		this.outputHeight = outputHeight;

		this.worldCopyTarget =
				new TextureTarget("silicene_world_copy", worldWidth, worldHeight, GpuFormat.RGBA8_UNORM, null);
		this.hudTarget =
				new TextureTarget("silicene_hud_overlay", outputWidth, outputHeight, GpuFormat.RGBA8_UNORM, null);
		this.handTarget =
				new TextureTarget("silicene_hand_overlay", outputWidth, outputHeight, GpuFormat.RGBA8_UNORM, null);
		this.syncPresentTarget =
				new TextureTarget("silicene_sync_present", outputWidth, outputHeight, GpuFormat.RGBA8_UNORM, null);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			long[] outputHandle = createStorageImage(
					device,
					stack,
					outputWidth,
					outputHeight,
					VK10.VK_FORMAT_R8G8B8A8_UNORM,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
					"output");
			this.outputImage = outputHandle[0];
			this.outputAllocation = outputHandle[1];
			this.outputImageView = outputHandle[2];

			long[] maskHandle = createStorageImage(
					device,
					stack,
					worldWidth,
					worldHeight,
					VK10.VK_FORMAT_R8_UINT,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
					"world_mask");
			this.handMaskImage = maskHandle[0];
			this.handMaskAllocation = maskHandle[1];
			this.handMaskImageView = maskHandle[2];

			long[] depthHandle = createStorageImage(
					device,
					stack,
					worldWidth,
					worldHeight,
					VK10.VK_FORMAT_R32_SFLOAT,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
					"world_depth");
			this.worldDepthImage = depthHandle[0];
			this.worldDepthAllocation = depthHandle[1];
			this.worldDepthImageView = depthHandle[2];

			VkCommandBuffer cmdBuf = encoder.allocateAndBeginTransientCommandBuffer();
			VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(3, stack);
			fillGeneralBarrier(
					barriers.get(0),
					this.outputImage,
					VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_READ_BIT);
			fillGeneralBarrier(
					barriers.get(1),
					this.handMaskImage,
					VK10.VK_ACCESS_SHADER_WRITE_BIT
							| VK10.VK_ACCESS_SHADER_READ_BIT
							| VK10.VK_ACCESS_TRANSFER_READ_BIT);
			fillGeneralBarrier(
					barriers.get(2),
					this.worldDepthImage,
					VK10.VK_ACCESS_SHADER_WRITE_BIT
							| VK10.VK_ACCESS_SHADER_READ_BIT
							| VK10.VK_ACCESS_TRANSFER_READ_BIT);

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

	private static long[] createStorageImage(
			VulkanDevice device, MemoryStack stack, int width, int height, int vkFormat, int usage, String label) {
		VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack)
				.sType$Default()
				.imageType(VK10.VK_IMAGE_TYPE_2D)
				.format(vkFormat)
				.mipLevels(1)
				.arrayLayers(1)
				.samples(VK10.VK_SAMPLE_COUNT_1_BIT)
				.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
				.usage(usage)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
				.initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
		imageInfo.extent().width(width).height(height).depth(1);

		VmaAllocationCreateInfo allocInfo =
				VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);

		LongBuffer pImage = stack.mallocLong(1);
		PointerBuffer pAlloc = stack.mallocPointer(1);
		int res = Vma.vmaCreateImage(device.vma(), imageInfo, allocInfo, pImage, pAlloc, null);
		if (res != VK10.VK_SUCCESS) {
			throw new IllegalStateException("vmaCreateImage failed for silicene " + label + " image: VkResult=" + res);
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
			throw new IllegalStateException(
					"vkCreateImageView failed for silicene " + label + " image: VkResult=" + viewRes);
		}
		return new long[] {image, allocation, pView.get(0)};
	}

	private static void fillGeneralBarrier(VkImageMemoryBarrier barrier, long image, int dstAccessMask) {
		barrier.sType$Default()
				.oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
				.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.image(image)
				.srcAccessMask(0)
				.dstAccessMask(dstAccessMask);
		barrier.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
	}

	public void destroy(VulkanDevice device) {
		if (this.worldCopyTarget != null) {
			this.worldCopyTarget.destroyBuffers();
			this.worldCopyTarget = null;
		}
		if (this.hudTarget != null) {
			this.hudTarget.destroyBuffers();
			this.hudTarget = null;
		}
		if (this.handTarget != null) {
			this.handTarget.destroyBuffers();
			this.handTarget = null;
		}
		if (this.syncPresentTarget != null) {
			this.syncPresentTarget.destroyBuffers();
			this.syncPresentTarget = null;
		}
		if (device != null) {
			if (this.outputImageView != 0L) {
				VK10.vkDestroyImageView(device.vkDevice(), this.outputImageView, null);
			}
			if (this.outputImage != 0L) {
				Vma.vmaDestroyImage(device.vma(), this.outputImage, this.outputAllocation);
			}
			if (this.handMaskImageView != 0L) {
				VK10.vkDestroyImageView(device.vkDevice(), this.handMaskImageView, null);
			}
			if (this.handMaskImage != 0L) {
				Vma.vmaDestroyImage(device.vma(), this.handMaskImage, this.handMaskAllocation);
			}
			if (this.worldDepthImageView != 0L) {
				VK10.vkDestroyImageView(device.vkDevice(), this.worldDepthImageView, null);
			}
			if (this.worldDepthImage != 0L) {
				Vma.vmaDestroyImage(device.vma(), this.worldDepthImage, this.worldDepthAllocation);
			}
		}
		this.outputImageView = 0L;
		this.outputImage = 0L;
		this.outputAllocation = 0L;
		this.handMaskImageView = 0L;
		this.handMaskImage = 0L;
		this.handMaskAllocation = 0L;
		this.worldDepthImageView = 0L;
		this.worldDepthImage = 0L;
		this.worldDepthAllocation = 0L;
		this.worldWidth = 0;
		this.worldHeight = 0;
		this.outputWidth = 0;
		this.outputHeight = 0;
	}
}
