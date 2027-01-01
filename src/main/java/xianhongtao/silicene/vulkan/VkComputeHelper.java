package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

/**
 * Shared low-level Vulkan resource creation, descriptor writing, barrier recording,
 * checked compute dispatch, and teardown helpers for Silicene compute pipelines and GPU image pools.
 */
final class VkComputeHelper {
	private VkComputeHelper() {}

	static long createShaderModule(VulkanDevice device, MemoryStack stack, byte[] spirv) {
		ByteBuffer codeBuf = MemoryUtil.memAlloc(spirv.length);
		try {
			codeBuf.put(spirv).flip();
			VkShaderModuleCreateInfo moduleInfo =
					VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(codeBuf);
			LongBuffer pModule = stack.mallocLong(1);
			checkVk(VK10.vkCreateShaderModule(device.vkDevice(), moduleInfo, null, pModule), "vkCreateShaderModule");
			return pModule.get(0);
		} finally {
			MemoryUtil.memFree(codeBuf);
		}
	}

	static long createSampler(VulkanDevice device, MemoryStack stack, int filter) {
		VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
				.sType$Default()
				.magFilter(filter)
				.minFilter(filter)
				.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.maxLod(1.0f);
		LongBuffer pSampler = stack.mallocLong(1);
		checkVk(VK10.vkCreateSampler(device.vkDevice(), samplerInfo, null, pSampler), "vkCreateSampler");
		return pSampler.get(0);
	}

	static long[] createDeviceBuffer(VulkanDevice device, MemoryStack stack, long sizeBytes, int usage, String label) {
		VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(sizeBytes)
				.usage(usage)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
		VmaAllocationCreateInfo allocInfo =
				VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
		LongBuffer pBuf = stack.mallocLong(1);
		PointerBuffer pAlloc = stack.mallocPointer(1);
		checkVk(
				Vma.vmaCreateBuffer(device.vma(), bufInfo, allocInfo, pBuf, pAlloc, null),
				"vmaCreateBuffer(" + label + ")");
		return new long[] {pBuf.get(0), pAlloc.get(0)};
	}

	static long[] createImage2D(
			VulkanDevice device, MemoryStack stack, int width, int height, int vkFormat, int usage, String label) {
		return createImage2D(device, stack, width, height, vkFormat, usage, null, label);
	}

	static long[] createImage2D(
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
		checkVk(
				Vma.vmaCreateImage(device.vma(), imageInfo, allocInfo, pImage, pAlloc, null),
				"vmaCreateImage(" + label + ")");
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
		checkVk(VK10.vkCreateImageView(device.vkDevice(), viewInfo, null, pView), "vkCreateImageView(" + label + ")");
		return new long[] {image, allocation, pView.get(0)};
	}

	static void bind(VkDescriptorSetLayoutBinding.Buffer buf, int idx, int type) {
		buf.get(idx).binding(idx).descriptorType(type).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
	}

	static long createSetLayout(VulkanDevice device, MemoryStack stack, VkDescriptorSetLayoutBinding.Buffer bindings) {
		VkDescriptorSetLayoutCreateInfo setLayoutInfo =
				VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
		LongBuffer pSetLayout = stack.mallocLong(1);
		checkVk(
				VK10.vkCreateDescriptorSetLayout(device.vkDevice(), setLayoutInfo, null, pSetLayout),
				"vkCreateDescriptorSetLayout");
		return pSetLayout.get(0);
	}

	static long createPipelineLayout(VulkanDevice device, MemoryStack stack, long setLayout, int pushSize) {
		VkPipelineLayoutCreateInfo layoutInfo =
				VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout));
		if (pushSize > 0) {
			VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
					.offset(0)
					.size(pushSize);
			layoutInfo.pPushConstantRanges(pushRange);
		}
		LongBuffer pLayout = stack.mallocLong(1);
		checkVk(VK10.vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, pLayout), "vkCreatePipelineLayout");
		return pLayout.get(0);
	}

	static long createComputePipeline(VulkanDevice device, MemoryStack stack, long pipelineLayout, long shaderModule) {
		VkComputePipelineCreateInfo.Buffer pipeInfo =
				VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(pipelineLayout);
		pipeInfo.stage()
				.sType$Default()
				.stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
				.module(shaderModule)
				.pName(stack.UTF8("main"));
		LongBuffer pPipeline = stack.mallocLong(1);
		checkVk(
				VK10.vkCreateComputePipelines(device.vkDevice(), VK10.VK_NULL_HANDLE, pipeInfo, null, pPipeline),
				"vkCreateComputePipelines");
		return pPipeline.get(0);
	}

	static VkDescriptorBufferInfo.Buffer bufInfo(MemoryStack stack, long buffer, long range) {
		return VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer).offset(0L).range(range);
	}

	static VkDescriptorImageInfo.Buffer imgInfo(MemoryStack stack, long sampler, long view) {
		return VkDescriptorImageInfo.calloc(1, stack)
				.sampler(sampler)
				.imageView(view)
				.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
	}

	static void writeBuf(
			VkWriteDescriptorSet write, long set, int binding, int type, VkDescriptorBufferInfo.Buffer info) {
		write.sType$Default()
				.dstSet(set)
				.dstBinding(binding)
				.descriptorType(type)
				.descriptorCount(1)
				.pBufferInfo(info);
	}

	static void writeImg(
			VkWriteDescriptorSet write, long set, int binding, int type, VkDescriptorImageInfo.Buffer info) {
		write.sType$Default()
				.dstSet(set)
				.dstBinding(binding)
				.descriptorType(type)
				.descriptorCount(1)
				.pImageInfo(info);
	}

	static void fillGeneralBarrier(VkImageMemoryBarrier barrier, long image, int dstAccessMask) {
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

	static void recordComputeToComputeBarrier(VkCommandBuffer cmdBuf, MemoryStack stack) {
		recordBarrier(
				cmdBuf,
				stack,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_WRITE_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
	}

	static void recordBarrier(
			VkCommandBuffer cmdBuf, MemoryStack stack, int srcStage, int dstStage, int srcAccess, int dstAccess) {
		VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.srcAccessMask(srcAccess)
				.dstAccessMask(dstAccess);
		VK10.vkCmdPipelineBarrier(cmdBuf, srcStage, dstStage, 0, barrier, null, null);
	}

	static VkImageCopy.Buffer makeColorCopyRegion(MemoryStack stack, int width, int height) {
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

	static int computeWorkgroupCount(int extent, int workgroupSize) {
		if (extent <= 0 || workgroupSize <= 0) {
			return 0;
		}
		return (extent + workgroupSize - 1) / workgroupSize;
	}

	static boolean dispatchChecked(VkCommandBuffer cmdBuf, int width, int height, int workgroupSize) {
		int groupsX = computeWorkgroupCount(width, workgroupSize);
		int groupsY = computeWorkgroupCount(height, workgroupSize);
		if (groupsX <= 0 || groupsY <= 0) {
			return false;
		}
		VK10.vkCmdDispatch(cmdBuf, groupsX, groupsY, 1);
		return true;
	}

	static float sanitizeFinite(float value, float fallback) {
		return Float.isFinite(value) ? value : fallback;
	}

	static void destroyPipelineTriple(VulkanDevice device, long pipeline, long layout, long setLayout) {
		if (pipeline != 0L) {
			VK10.vkDestroyPipeline(device.vkDevice(), pipeline, null);
		}
		if (layout != 0L) {
			VK10.vkDestroyPipelineLayout(device.vkDevice(), layout, null);
		}
		if (setLayout != 0L) {
			VK10.vkDestroyDescriptorSetLayout(device.vkDevice(), setLayout, null);
		}
	}

	static void destroyShader(VulkanDevice device, long module) {
		if (module != 0L) {
			VK10.vkDestroyShaderModule(device.vkDevice(), module, null);
		}
	}

	static void destroyImage(VulkanDevice device, long image, long alloc, long view) {
		if (view != 0L) {
			VK10.vkDestroyImageView(device.vkDevice(), view, null);
		}
		if (image != 0L) {
			Vma.vmaDestroyImage(device.vma(), image, alloc);
		}
	}

	static void checkVk(int result, String call) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(call + " failed: VkResult=" + result);
		}
	}
}
