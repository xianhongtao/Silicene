package xianhongtao.silicene.vulkan;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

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
			long[] outputHandle = VkComputeHelper.createImage2D(
					device,
					stack,
					outputWidth,
					outputHeight,
					VK10.VK_FORMAT_R8G8B8A8_UNORM,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
					"silicene_output");
			this.outputImage = outputHandle[0];
			this.outputAllocation = outputHandle[1];
			this.outputImageView = outputHandle[2];

			long[] maskHandle = VkComputeHelper.createImage2D(
					device,
					stack,
					worldWidth,
					worldHeight,
					VK10.VK_FORMAT_R8_UINT,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
					"silicene_world_mask");
			this.handMaskImage = maskHandle[0];
			this.handMaskAllocation = maskHandle[1];
			this.handMaskImageView = maskHandle[2];

			long[] depthHandle = VkComputeHelper.createImage2D(
					device,
					stack,
					worldWidth,
					worldHeight,
					VK10.VK_FORMAT_R32_SFLOAT,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
					"silicene_world_depth");
			this.worldDepthImage = depthHandle[0];
			this.worldDepthAllocation = depthHandle[1];
			this.worldDepthImageView = depthHandle[2];

			VkCommandBuffer cmdBuf = encoder.allocateAndBeginTransientCommandBuffer();
			VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(3, stack);
			VkComputeHelper.fillGeneralBarrier(
					barriers.get(0),
					this.outputImage,
					VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_READ_BIT);
			VkComputeHelper.fillGeneralBarrier(
					barriers.get(1),
					this.handMaskImage,
					VK10.VK_ACCESS_SHADER_WRITE_BIT
							| VK10.VK_ACCESS_SHADER_READ_BIT
							| VK10.VK_ACCESS_TRANSFER_READ_BIT);
			VkComputeHelper.fillGeneralBarrier(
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
			VkComputeHelper.destroyImage(device, this.outputImage, this.outputAllocation, this.outputImageView);
			VkComputeHelper.destroyImage(device, this.handMaskImage, this.handMaskAllocation, this.handMaskImageView);
			VkComputeHelper.destroyImage(
					device, this.worldDepthImage, this.worldDepthAllocation, this.worldDepthImageView);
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
