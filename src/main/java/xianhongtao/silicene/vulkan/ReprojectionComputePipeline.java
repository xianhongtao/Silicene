package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.joml.Matrix4f;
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
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.warp.OverscanController;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

public final class ReprojectionComputePipeline {
	private static final String SHADER_RESOURCE = "assets/silicene/shaders/reproject_3dof.comp";
	private static final int PUSH_CONSTANT_SIZE = 108;
	private static final int WORKGROUP_SIZE = 16;

	public static final int FLAG_HUD_OVERLAY = 1;
	public static final int FLAG_HAND_OVERLAY = 2;
	public static final int FLAG_HAND_MASK = 4;
	public static final int FLAG_FLIP_Y_OUTPUT = 8;
	public static final int FLAG_SWAP_RB = 16;

	private long shaderModule;
	private long sampler;
	private long nearestSampler;
	private long descriptorSetLayout;
	private long pipelineLayout;
	private long pipeline;
	private long descriptorPool;
	private long descriptorSet;

	private final Matrix4f relRotScratch = new Matrix4f();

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
					.magFilter(VK10.VK_FILTER_LINEAR)
					.minFilter(VK10.VK_FILTER_LINEAR)
					.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
					.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.maxLod(1.0f);
			LongBuffer pSampler = stack.mallocLong(1);
			checkVk(VK10.vkCreateSampler(device.vkDevice(), samplerInfo, null, pSampler), "vkCreateSampler");
			this.sampler = pSampler.get(0);

			VkSamplerCreateInfo nearestInfo = VkSamplerCreateInfo.calloc(stack)
					.sType$Default()
					.magFilter(VK10.VK_FILTER_NEAREST)
					.minFilter(VK10.VK_FILTER_NEAREST)
					.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
					.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.maxLod(1.0f);
			checkVk(VK10.vkCreateSampler(device.vkDevice(), nearestInfo, null, pSampler), "vkCreateSampler(nearest)");
			this.nearestSampler = pSampler.get(0);

			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(5, stack);
			for (int i = 0; i < 3; i++) {
				bindings.get(i)
						.binding(i)
						.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
						.descriptorCount(1)
						.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
			}
			bindings.get(3)
					.binding(3)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.descriptorCount(1)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
			bindings.get(4)
					.binding(4)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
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

			VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
			poolSizes
					.get(0)
					.type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(4);
			poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);

			VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
					.sType$Default()
					.maxSets(1)
					.pPoolSizes(poolSizes);
			LongBuffer pPool = stack.mallocLong(1);
			checkVk(VK10.vkCreateDescriptorPool(device.vkDevice(), poolInfo, null, pPool), "vkCreateDescriptorPool");
			this.descriptorPool = pPool.get(0);

			VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
					.sType$Default()
					.descriptorPool(this.descriptorPool)
					.pSetLayouts(stack.longs(this.descriptorSetLayout));
			LongBuffer pSet = stack.mallocLong(1);
			checkVk(VK10.vkAllocateDescriptorSets(device.vkDevice(), allocInfo, pSet), "vkAllocateDescriptorSets");
			this.descriptorSet = pSet.get(0);
		}
	}

	public void recordDispatch(
			VulkanDevice device,
			VkCommandBuffer cmdBuf,
			OffscreenLayerTargets targets,
			long destVkImage,
			OverscanController.Layout overscan,
			CameraPose renderPose,
			CameraPose presentPose,
			boolean hasHud,
			boolean hasHand,
			boolean hasHandMask) {
		long worldView =
				RenderPearlBridge.getVkImageView(targets.worldCopyTarget().getColorTextureView());
		long hudView = RenderPearlBridge.getVkImageView(targets.hudTarget().getColorTextureView());
		long handView = RenderPearlBridge.getVkImageView(targets.handTarget().getColorTextureView());
		long handMaskView = targets.handMaskVkImageView();
		long outputView = targets.outputVkImageView();
		if (destVkImage == 0L) {
			return;
		}

		int outputWidth = targets.outputWidth();
		int outputHeight = targets.outputHeight();
		float scaleX = overscan != null ? overscan.scaleX() : 1.0f;
		float scaleY = overscan != null ? overscan.scaleY() : 1.0f;
		int cropX = overscan != null ? overscan.cropOffsetX() : 0;
		int cropY = overscan != null ? overscan.cropOffsetY() : 0;

		recordDispatchRaw(
				device,
				cmdBuf,
				worldView,
				hudView,
				handView,
				handMaskView,
				outputView,
				outputWidth,
				outputHeight,
				scaleX,
				scaleY,
				cropX,
				cropY,
				renderPose,
				presentPose,
				hasHud,
				hasHand,
				hasHandMask,
				0);

		try (MemoryStack stack = MemoryStack.stackPush()) {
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
			region.extent().width(outputWidth).height(outputHeight).depth(1);

			VK10.vkCmdCopyImage(
					cmdBuf,
					targets.outputVkImage(),
					VK10.VK_IMAGE_LAYOUT_GENERAL,
					destVkImage,
					VK10.VK_IMAGE_LAYOUT_GENERAL,
					region);

			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);
		}
	}

	public void recordDispatchRaw(
			VulkanDevice device,
			VkCommandBuffer cmdBuf,
			long worldView,
			long hudView,
			long handView,
			long handMaskView,
			long outputView,
			int width,
			int height,
			CameraPose renderPose,
			CameraPose presentPose,
			boolean hasHud,
			boolean hasHand,
			boolean hasHandMask) {
		recordDispatchRaw(
				device,
				cmdBuf,
				worldView,
				hudView,
				handView,
				handMaskView,
				outputView,
				width,
				height,
				renderPose,
				presentPose,
				hasHud,
				hasHand,
				hasHandMask,
				0);
	}

	public void recordDispatchRaw(
			VulkanDevice device,
			VkCommandBuffer cmdBuf,
			long worldView,
			long hudView,
			long handView,
			long handMaskView,
			long outputView,
			int outputWidth,
			int outputHeight,
			CameraPose renderPose,
			CameraPose presentPose,
			boolean hasHud,
			boolean hasHand,
			boolean hasHandMask,
			int extraFlags) {
		recordDispatchRaw(
				device,
				cmdBuf,
				worldView,
				hudView,
				handView,
				handMaskView,
				outputView,
				outputWidth,
				outputHeight,
				1.0f,
				1.0f,
				0,
				0,
				renderPose,
				presentPose,
				hasHud,
				hasHand,
				hasHandMask,
				extraFlags);
	}

	public void recordDispatchRaw(
			VulkanDevice device,
			VkCommandBuffer cmdBuf,
			long worldView,
			long hudView,
			long handView,
			long handMaskView,
			long outputView,
			int outputWidth,
			int outputHeight,
			float overscanScaleX,
			float overscanScaleY,
			int cropOffsetX,
			int cropOffsetY,
			CameraPose renderPose,
			CameraPose presentPose,
			boolean hasHud,
			boolean hasHand,
			boolean hasHandMask,
			int extraFlags) {
		if (!isInitialized()
				|| worldView == 0L
				|| hudView == 0L
				|| handView == 0L
				|| handMaskView == 0L
				|| outputView == 0L
				|| outputWidth <= 0
				|| outputHeight <= 0) {
			return;
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorImageInfo.Buffer worldInfo = VkDescriptorImageInfo.calloc(1, stack)
					.sampler(this.sampler)
					.imageView(worldView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer hudInfo = VkDescriptorImageInfo.calloc(1, stack)
					.sampler(this.sampler)
					.imageView(hudView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer handInfo = VkDescriptorImageInfo.calloc(1, stack)
					.sampler(this.sampler)
					.imageView(handView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer outInfo = VkDescriptorImageInfo.calloc(1, stack)
					.imageView(outputView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
			VkDescriptorImageInfo.Buffer handMaskInfo = VkDescriptorImageInfo.calloc(1, stack)
					.sampler(this.nearestSampler)
					.imageView(handMaskView)
					.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(5, stack);
			writes.get(0)
					.sType$Default()
					.dstSet(this.descriptorSet)
					.dstBinding(0)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.pImageInfo(worldInfo);
			writes.get(1)
					.sType$Default()
					.dstSet(this.descriptorSet)
					.dstBinding(1)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.pImageInfo(hudInfo);
			writes.get(2)
					.sType$Default()
					.dstSet(this.descriptorSet)
					.dstBinding(2)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.pImageInfo(handInfo);
			writes.get(3)
					.sType$Default()
					.dstSet(this.descriptorSet)
					.dstBinding(3)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.descriptorCount(1)
					.pImageInfo(outInfo);
			writes.get(4)
					.sType$Default()
					.dstSet(this.descriptorSet)
					.dstBinding(4)
					.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(1)
					.pImageInfo(handMaskInfo);
			VK10.vkUpdateDescriptorSets(device.vkDevice(), writes, null);

			VulkanCommandEncoder.memoryBarrier(cmdBuf, stack);

			VK10.vkCmdBindPipeline(cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
			VK10.vkCmdBindDescriptorSets(
					cmdBuf,
					VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
					this.pipelineLayout,
					0,
					stack.longs(this.descriptorSet),
					null);

			CameraPose.computeRelativeRotationWithEffects4f(renderPose, presentPose, this.relRotScratch);
			ByteBuffer pushBuf = stack.malloc(PUSH_CONSTANT_SIZE);
			this.relRotScratch.get(0, pushBuf);
			// Separate source FOV (captured world frame) and live target FOV (180Hz smooth sprint/speed/bow zoom).
			float dstTanY = presentPose.tanHalfFovY();
			float dstTanX = dstTanY * renderPose.aspect();
			pushBuf.putFloat(64, renderPose.tanHalfFovX());
			pushBuf.putFloat(68, renderPose.tanHalfFovY());
			pushBuf.putFloat(72, dstTanX);
			pushBuf.putFloat(76, dstTanY);
			pushBuf.putFloat(80, overscanScaleX);
			pushBuf.putFloat(84, overscanScaleY);
			pushBuf.putInt(88, outputWidth);
			pushBuf.putInt(92, outputHeight);
			pushBuf.putInt(96, cropOffsetX);
			pushBuf.putInt(100, cropOffsetY);
			int flags = (hasHud ? FLAG_HUD_OVERLAY : 0)
					| (hasHand ? FLAG_HAND_OVERLAY : 0)
					| (hasHandMask ? FLAG_HAND_MASK : 0)
					| extraFlags;
			pushBuf.putInt(104, flags);
			pushBuf.position(0).limit(PUSH_CONSTANT_SIZE);

			VK10.vkCmdPushConstants(cmdBuf, this.pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushBuf);

			int groupsX = (outputWidth + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
			int groupsY = (outputHeight + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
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
			if (this.nearestSampler != 0L) {
				VK10.vkDestroySampler(device.vkDevice(), this.nearestSampler, null);
			}
			if (this.shaderModule != 0L) {
				VK10.vkDestroyShaderModule(device.vkDevice(), this.shaderModule, null);
			}
		}
		this.descriptorPool = 0L;
		this.descriptorSet = 0L;
		this.pipeline = 0L;
		this.pipelineLayout = 0L;
		this.descriptorSetLayout = 0L;
		this.sampler = 0L;
		this.nearestSampler = 0L;
		this.shaderModule = 0L;
	}

	private static void checkVk(int result, String call) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(call + " failed: VkResult=" + result);
		}
	}
}
