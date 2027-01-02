package xianhongtao.silicene.vulkan;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.List;

public final class OffscreenLayerTargets {
	private int worldWidth;
	private int worldHeight;
	private int outputWidth;
	private int outputHeight;

	private TextureTarget worldCopyTarget;
	private TextureTarget hudTarget;
	private TextureTarget handTarget;
	private TextureTarget syncPresentTarget;

	private TrackedVkImage output;
	private TrackedVkImage handMask;
	private TrackedVkImage worldDepth;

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
		return this.output != null ? this.output.image() : 0L;
	}

	public long outputVkImageView() {
		return this.output != null ? this.output.imageView() : 0L;
	}

	public long handMaskVkImage() {
		return this.handMask != null ? this.handMask.image() : 0L;
	}

	public long handMaskVkImageView() {
		return this.handMask != null ? this.handMask.imageView() : 0L;
	}

	public long worldDepthVkImage() {
		return this.worldDepth != null ? this.worldDepth.image() : 0L;
	}

	public long worldDepthVkImageView() {
		return this.worldDepth != null ? this.worldDepth.imageView() : 0L;
	}

	public boolean isInitialized() {
		return this.worldCopyTarget != null
				&& this.output != null
				&& this.output.isValid()
				&& this.handMask != null
				&& this.handMask.isValid()
				&& this.worldDepth != null
				&& this.worldDepth.isValid();
	}

	public boolean needsResize(int worldWidth, int worldHeight, int outputWidth, int outputHeight) {
		return !isInitialized()
				|| this.worldWidth != worldWidth
				|| this.worldHeight != worldHeight
				|| this.outputWidth != outputWidth
				|| this.outputHeight != outputHeight;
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
		if (!needsResize(worldWidth, worldHeight, outputWidth, outputHeight)) {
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
			this.output = TrackedVkImage.createOwned(
					device,
					stack,
					outputWidth,
					outputHeight,
					VK10.VK_FORMAT_R8G8B8A8_UNORM,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
					null,
					"silicene_output");

			this.handMask = TrackedVkImage.createOwned(
					device,
					stack,
					worldWidth,
					worldHeight,
					VK10.VK_FORMAT_R8_UINT,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
					null,
					"silicene_world_mask");

			this.worldDepth = TrackedVkImage.createOwned(
					device,
					stack,
					worldWidth,
					worldHeight,
					VK10.VK_FORMAT_R32_SFLOAT,
					VK10.VK_IMAGE_USAGE_STORAGE_BIT
							| VK10.VK_IMAGE_USAGE_SAMPLED_BIT
							| VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
					null,
					"silicene_world_depth");

			VkCommandBuffer cmdBuf = encoder.allocateAndBeginTransientCommandBuffer();
			TrackedVkImage.transitionBatchToGeneral(
					cmdBuf,
					stack,
					List.of(this.output, this.handMask, this.worldDepth),
					VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
					VK10.VK_ACCESS_SHADER_WRITE_BIT
							| VK10.VK_ACCESS_SHADER_READ_BIT
							| VK10.VK_ACCESS_TRANSFER_READ_BIT);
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
		if (this.output != null) {
			this.output.destroy(device);
			this.output = null;
		}
		if (this.handMask != null) {
			this.handMask.destroy(device);
			this.handMask = null;
		}
		if (this.worldDepth != null) {
			this.worldDepth.destroy(device);
			this.worldDepth = null;
		}
		this.worldWidth = 0;
		this.worldHeight = 0;
		this.outputWidth = 0;
		this.outputHeight = 0;
	}

	public void clearHandlesOnly() {
		this.worldCopyTarget = null;
		this.hudTarget = null;
		this.handTarget = null;
		this.syncPresentTarget = null;
		if (this.output != null) {
			this.output.clearHandlesOnly();
			this.output = null;
		}
		if (this.handMask != null) {
			this.handMask.clearHandlesOnly();
			this.handMask = null;
		}
		if (this.worldDepth != null) {
			this.worldDepth.clearHandlesOnly();
			this.worldDepth = null;
		}
		this.worldWidth = 0;
		this.worldHeight = 0;
		this.outputWidth = 0;
		this.outputHeight = 0;
	}
}
