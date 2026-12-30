package xianhongtao.silicene.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.mixin.accessor.VulkanTransientMemoryAccessor;

/**
 * Splits RenderPearl's monolithic per-frame Vulkan graphics queue submission into smaller
 * multi-pass batches while async reprojection is active. This creates fine-grained WDDM
 * DMA-packet preemption boundaries (~1-3 ms instead of a single 20-30 ms Iris submission)
 * so high-priority D3D12/Vulkan present queues can cut in without stalling for a full world frame.
 */
@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
	@Unique private static final int SILICENE_SPLIT_EVERY_PASSES =
			Math.max(0, Integer.getInteger("silicene.splitEveryPasses", 2));

	@Shadow
	@Final
	private VulkanDevice device;

	@Shadow
	@Final
	private VulkanTransientMemory transientMemory;

	@Shadow
	private VulkanQueue.Submission submissionBuilder;

	@Shadow
	private VkCommandBuffer currentInitCommandBuffer;

	@Shadow
	private VkCommandBuffer currentCommandBuffer;

	@Shadow
	private VulkanRenderPass currentRenderPass;

	@Shadow
	private void endCommandBuffer() {
		throw new AssertionError();
	}

	@Unique private int silicene$passesSinceFlush;

	@Unique private int silicene$flushesThisFrame;

	@Inject(method = "submitRenderPass", at = @At("TAIL"))
	private void silicene$splitAfterRenderPass(CallbackInfo ci) {
		if (SILICENE_SPLIT_EVERY_PASSES <= 0) {
			return;
		}
		if (!Silicene.getController().isSwapchainTakenOver()) {
			return;
		}
		if (this.currentRenderPass != null) {
			return;
		}
		this.silicene$passesSinceFlush++;
		if (this.silicene$passesSinceFlush >= SILICENE_SPLIT_EVERY_PASSES) {
			this.silicene$passesSinceFlush = 0;
			silicene$flushMidFrame();
		}
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void silicene$onEndOfFrameSubmit(CallbackInfo ci) {
		if (this.silicene$flushesThisFrame > 0) {
			Silicene.getController().recordMidFrameSplits(this.silicene$flushesThisFrame);
		}
		this.silicene$passesSinceFlush = 0;
		this.silicene$flushesThisFrame = 0;
	}

	@Unique private void silicene$flushMidFrame() {
		if (this.currentRenderPass != null || this.submissionBuilder == null) {
			return;
		}
		if (this.currentCommandBuffer == null && this.currentInitCommandBuffer == null) {
			return;
		}

		// Close the transient-memory staging command buffer that sits at the front of submissionBuilder.
		VulkanTransientMemoryAccessor tm = (VulkanTransientMemoryAccessor) this.transientMemory;
		VkCommandBuffer tmCmdBuf = tm != null ? tm.silicene$getCommandBuffer() : null;
		if (tmCmdBuf != null) {
			if (tm.silicene$isAnyCommandRecorded()) {
				try (MemoryStack stack = MemoryStack.stackPush()) {
					VulkanCommandEncoder.memoryBarrier(tmCmdBuf, stack);
				}
				// Force subsequent passes to allocate a fresh TransferPair whose copy runs in the next slice.
				// Underlying staging/gpu blocks stay owned by stagingBlockAllocator/gpuBlockAllocator until
				// endSubmit().
				tm.silicene$getGpuMappedBlockAllocator().rotate();
				tm.silicene$setAnyCommandRecorded(false);
			}
			int endRes = VK12.vkEndCommandBuffer(tmCmdBuf);
			if (endRes != VK10.VK_SUCCESS) {
				throw new IllegalStateException(
						"Silicene mid-frame vkEndCommandBuffer(transientMemory) failed: " + endRes);
			}
			tm.silicene$setCommandBuffer(null);
		}

		// Flush accumulated passes as a standalone VkQueueSubmit2KHR batch without advancing currentSubmitIndex.
		// All command buffers remain live in currentCommandPool() until the frame's final submit() completes.
		this.endCommandBuffer();
		this.submissionBuilder.close();
		this.submissionBuilder = this.device.graphicsQueue().beginSubmit();

		if (tmCmdBuf != null) {
			this.transientMemory.beginSubmit();
		}
		this.silicene$flushesThisFrame++;
	}
}
