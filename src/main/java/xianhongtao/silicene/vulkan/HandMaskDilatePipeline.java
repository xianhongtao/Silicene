package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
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
			ByteBuffer codeBuf = stack.malloc(spirv.length);
			codeBuf.put(spirv).flip();

			VkShaderModuleCreateInfo moduleInfo =
					VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(codeBuf);
			LongBuffer pModule = stack.mallocLong(1);
			checkVk(VK10.vkCreateShaderModule(device.vkDevice(), moduleInfo, null, pModule), "vkCreateShaderModule");
			this.shaderModule = pModule.get(0);

			VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
					.sType$Default()
					.magFilter(VK10.VK_FILTER_NEAREST)
					.minFilter(VK10.VK_FILTER_NEAREST)
					.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
					.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.maxLod(1.0f);
			LongBuffer pSampler = stack.mallocLong(1);
			checkVk(VK10.vkCreateSampler(device.vkDevice(), samplerInfo, null, pSampler), "vkCreateSampler");
			this.sampler = pSampler.get(0);

			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
			bindings.get(0)
					.binding(0)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
			bindings.get(1)
					.binding(1)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
			bindings.get(2)
					.binding(2)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.descriptorCount(1)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
			bindings.get(3)
					.binding(3)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.descriptorCount(1)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

			VkDescriptorSetLayoutCreateInfo setLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pBindings(bindings);
			LongBuffer pSetLayout = stack.mallocLong(1);
			checkVk(
					VK10.vkCreateDescriptorSetLayout(device.vkDevice(), setLayoutInfo, null, pSetLayout),
					"vkCreateDescriptorSetLayout");
			this.descriptorSetLayout = pSetLayout.get(0);

			VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
					.offset(0)
					.size(PUSH_CONSTANT_SIZE);

			VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pSetLayouts(stack.longs(this.descriptorSetLayout))
					.pPushConstantRanges(pushRange);
			LongBuffer pPipelineLayout = stack.mallocLong(1);
			checkVk(
					VK10.vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, pPipelineLayout),
					"vkCreatePipelineLayout");
			this.pipelineLayout = pPipelineLayout.get(0);

			VkComputePipelineCreateInfo.Buffer pipeInfo =
					VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(this.pipelineLayout);
			pipeInfo.stage()
					.sType$Default()
					.stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
					.module(this.shaderModule)
					.pName(stack.UTF8("main"));
			LongBuffer pPipeline = stack.mallocLong(1);
			checkVk(
					VK10.vkCreateComputePipelines(device.vkDevice(), VK10.VK_NULL_HANDLE, pipeInfo, null, pPipeline),
					"vkCreateComputePipelines");
			this.pipeline = pPipeline.get(0);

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
			checkVk(VK10.vkCreateDescriptorPool(device.vkDevice(), poolInfo, null, pPool), "vkCreateDescriptorPool");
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
			checkVk(VK10.vkAllocateDescriptorSets(device.vkDevice(), allocInfo, pSets), "vkAllocateDescriptorSets");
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
			VkDescriptorImageInfo.Buffer dAInfo = VkDescriptorImageInfo.calloc(1, stack)
					.sampler(this.sampler)
					.imageView(depthAView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer dBInfo = VkDescriptorImageInfo.calloc(1, stack)
					.sampler(this.sampler)
					.imageView(depthBView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer depthOutInfo = VkDescriptorImageInfo.calloc(1, stack)
					.imageView(worldDepthOutView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer maskOutInfo = VkDescriptorImageInfo.calloc(1, stack)
					.imageView(worldMaskOutView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
			writes.get(0)
					.sType$Default()
					.dstSet(targetSet)
					.dstBinding(0)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.pImageInfo(dAInfo);
			writes.get(1)
					.sType$Default()
					.dstSet(targetSet)
					.dstBinding(1)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.pImageInfo(dBInfo);
			writes.get(2)
					.sType$Default()
					.dstSet(targetSet)
					.dstBinding(2)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.descriptorCount(1)
					.pImageInfo(depthOutInfo);
			writes.get(3)
					.sType$Default()
					.dstSet(targetSet)
					.dstBinding(3)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.descriptorCount(1)
					.pImageInfo(maskOutInfo);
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
			if (this.pipeline != 0L) {
				VK10.vkDestroyPipeline(device.vkDevice(), this.pipeline, null);
			}
			if (this.pipelineLayout != 0L) {
				VK10.vkDestroyPipelineLayout(device.vkDevice(), this.pipelineLayout, null);
			}
			if (this.descriptorSetLayout != 0L) {
				VK10.vkDestroyDescriptorSetLayout(device.vkDevice(), this.descriptorSetLayout, null);
			}
			if (this.sampler != 0L) {
				VK10.vkDestroySampler(device.vkDevice(), this.sampler, null);
			}
			if (this.shaderModule != 0L) {
				VK10.vkDestroyShaderModule(device.vkDevice(), this.shaderModule, null);
			}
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

	private static void checkVk(int result, String call) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(call + " failed: VkResult=" + result);
		}
	}
}
