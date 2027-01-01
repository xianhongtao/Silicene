package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

/**
 * Unified depth + multi-bit semantic mask capture pipeline ({@code capture_depth_mask.comp}).
 * Supports both Iris ({@code depthtex1}/{@code depthtex2}) and Vanilla (pre-hand world depth
 * + post-hand depth) capture paths into {@code R32_SFLOAT} depth and {@code R8_UINT} mask images.
 */
public final class HandMaskDilatePipeline {
	private static final String SHADER_RESOURCE = "assets/silicene/shaders/capture_depth_mask.comp";
	private static final int PUSH_CONSTANT_SIZE = 20;
	private static final int WORKGROUP_SIZE = 16;
	private static final int RING_SLOTS = 4;
	private static final float DEFAULT_EPSILON = 1.0e-5f;

	public static final int MODE_IRIS = 0;
	public static final int MODE_VANILLA_DEPTH_ONLY = 1;
	public static final int MODE_VANILLA_MASK = 2;
	public static final int MODE_NO_HAND_MASK = 3;

	private long shaderModule;
	private long sampler;
	private long descriptorSetLayout;
	private long pipelineLayout;
	private long pipeline;
	private long descriptorPool;
	private final long[] depthCopySets = new long[RING_SLOTS];
	private final long[] maskGenSets = new long[RING_SLOTS];
	private int depthCopyRingIdx;
	private int maskGenRingIdx;

	public boolean isInitialized() {
		return this.pipeline != 0L;
	}

	public void init(VulkanDevice device) {
		if (isInitialized()) {
			return;
		}
		byte[] spirv = SpirvCompiler.compileComputeResource(SHADER_RESOURCE);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			this.shaderModule = VkComputeHelper.createShaderModule(device, stack, spirv);
			this.sampler = VkComputeHelper.createSampler(device, stack, VK10.VK_FILTER_NEAREST);

			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
			VkComputeHelper.bind(bindings, 0, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			VkComputeHelper.bind(bindings, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			VkComputeHelper.bind(bindings, 2, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
			VkComputeHelper.bind(bindings, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);

			this.descriptorSetLayout = VkComputeHelper.createSetLayout(device, stack, bindings);
			this.pipelineLayout =
					VkComputeHelper.createPipelineLayout(device, stack, this.descriptorSetLayout, PUSH_CONSTANT_SIZE);
			this.pipeline =
					VkComputeHelper.createComputePipeline(device, stack, this.pipelineLayout, this.shaderModule);

			int totalSets = RING_SLOTS * 2;
			VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
			poolSizes
					.get(0)
					.type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(totalSets * 2);
			poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(totalSets * 2);

			VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
					.sType$Default()
					.maxSets(totalSets)
					.pPoolSizes(poolSizes);
			LongBuffer pPool = stack.mallocLong(1);
			VkComputeHelper.checkVk(
					VK10.vkCreateDescriptorPool(device.vkDevice(), poolInfo, null, pPool), "vkCreateDescriptorPool");
			this.descriptorPool = pPool.get(0);

			LongBuffer layouts = stack.mallocLong(totalSets);
			for (int i = 0; i < totalSets; i++) {
				layouts.put(i, this.descriptorSetLayout);
			}
			VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
					.sType$Default()
					.descriptorPool(this.descriptorPool)
					.pSetLayouts(layouts);
			LongBuffer pSets = stack.mallocLong(totalSets);
			VkComputeHelper.checkVk(
					VK10.vkAllocateDescriptorSets(device.vkDevice(), allocInfo, pSets), "vkAllocateDescriptorSets");
			for (int i = 0; i < RING_SLOTS; i++) {
				this.depthCopySets[i] = pSets.get(i);
				this.maskGenSets[i] = pSets.get(RING_SLOTS + i);
			}
			this.depthCopyRingIdx = 0;
			this.maskGenRingIdx = 0;
		}
	}

	public void recordDispatch(
			VulkanDevice device,
			VkCommandBuffer cmdBuf,
			long depthAView,
			long depthBView,
			long worldDepthOutView,
			long worldMaskOutView,
			int width,
			int height,
			int radius,
			int mode) {
		if (!isInitialized()
				|| depthAView == 0L
				|| depthBView == 0L
				|| worldDepthOutView == 0L
				|| worldMaskOutView == 0L
				|| width <= 0
				|| height <= 0) {
			return;
		}
		int clampedRadius = Math.max(0, Math.min(4, radius));
		// Use separate ring-buffered descriptor sets for depth copy vs mask generation so neither
		// intra-frame Vanilla dispatches nor frames-in-flight ever mutate a pending descriptor set
		// (VUID-vkUpdateDescriptorSets-None-03047).
		long targetSet;
		if (mode == MODE_VANILLA_DEPTH_ONLY) {
			targetSet = this.depthCopySets[this.depthCopyRingIdx];
			this.depthCopyRingIdx = (this.depthCopyRingIdx + 1) % RING_SLOTS;
		} else {
			targetSet = this.maskGenSets[this.maskGenRingIdx];
			this.maskGenRingIdx = (this.maskGenRingIdx + 1) % RING_SLOTS;
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorImageInfo.Buffer dAInfo = VkComputeHelper.imgInfo(stack, this.sampler, depthAView);
			VkDescriptorImageInfo.Buffer dBInfo = VkComputeHelper.imgInfo(stack, this.sampler, depthBView);
			VkDescriptorImageInfo.Buffer depthOutInfo = VkComputeHelper.imgInfo(stack, 0L, worldDepthOutView);
			VkDescriptorImageInfo.Buffer maskOutInfo = VkComputeHelper.imgInfo(stack, 0L, worldMaskOutView);

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
			VkComputeHelper.writeImg(
					writes.get(0), targetSet, 0, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, dAInfo);
			VkComputeHelper.writeImg(
					writes.get(1), targetSet, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, dBInfo);
			VkComputeHelper.writeImg(writes.get(2), targetSet, 2, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, depthOutInfo);
			VkComputeHelper.writeImg(writes.get(3), targetSet, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, maskOutInfo);
			VK10.vkUpdateDescriptorSets(device.vkDevice(), writes, null);

			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);

			VK10.vkCmdBindPipeline(cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
			VK10.vkCmdBindDescriptorSets(
					cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.pipelineLayout, 0, stack.longs(targetSet), null);

			ByteBuffer pushBuf = stack.malloc(PUSH_CONSTANT_SIZE);
			pushBuf.putInt(0, width);
			pushBuf.putInt(4, height);
			pushBuf.putInt(8, clampedRadius);
			pushBuf.putInt(12, mode);
			pushBuf.putFloat(16, DEFAULT_EPSILON);
			pushBuf.position(0).limit(PUSH_CONSTANT_SIZE);

			VK10.vkCmdPushConstants(cmdBuf, this.pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushBuf);

			int groupsX = (width + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
			int groupsY = (height + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
			VK10.vkCmdDispatch(cmdBuf, groupsX, groupsY, 1);

			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);
		}
	}

	public void destroy(VulkanDevice device) {
		if (device != null) {
			if (this.descriptorPool != 0L) {
				VK10.vkDestroyDescriptorPool(device.vkDevice(), this.descriptorPool, null);
			}
			VkComputeHelper.destroyPipelineTriple(device, this.pipeline, this.pipelineLayout, this.descriptorSetLayout);
			if (this.sampler != 0L) {
				VK10.vkDestroySampler(device.vkDevice(), this.sampler, null);
			}
			VkComputeHelper.destroyShader(device, this.shaderModule);
		}
		this.descriptorPool = 0L;
		for (int i = 0; i < RING_SLOTS; i++) {
			this.depthCopySets[i] = 0L;
			this.maskGenSets[i] = 0L;
		}
		this.depthCopyRingIdx = 0;
		this.maskGenRingIdx = 0;
		this.pipeline = 0L;
		this.pipelineLayout = 0L;
		this.descriptorSetLayout = 0L;
		this.sampler = 0L;
		this.shaderModule = 0L;
	}
}
