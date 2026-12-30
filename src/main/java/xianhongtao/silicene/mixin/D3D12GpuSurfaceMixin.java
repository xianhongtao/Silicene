package xianhongtao.silicene.mixin;

import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueueDesc;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Device;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import xianhongtao.silicene.vulkan.VulkanPriorityHelper;

import java.nio.LongBuffer;

@Mixin(D3D12GpuSurface.class)
public abstract class D3D12GpuSurfaceMixin {
	@Shadow
	@Final
	private VulkanDevice vulkanDevice;

	@Redirect(
			method = "<init>",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lcom/mojang/renderpearl/util/dx/d3d12/D3D12Device;createCommandQueue(Lcom/mojang/renderpearl/util/dx/d3d12/D3D12CommandQueueDesc;)Lcom/mojang/renderpearl/util/dx/d3d12/D3D12CommandQueue;"))
	private D3D12CommandQueue silicene$createHighPriorityD3D12Queue(
			D3D12Device d3d12Device, D3D12CommandQueueDesc desc) {
		return VulkanPriorityHelper.createHighPriorityD3D12Queue(d3d12Device, desc);
	}

	@Redirect(
			method = "configure",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lorg/lwjgl/vulkan/VK12;vkCreateImage(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkImageCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
	private int silicene$createImportedImageConcurrent(
			VkDevice vkDevice, VkImageCreateInfo createInfo, VkAllocationCallbacks allocator, LongBuffer pImage) {
		return VulkanPriorityHelper.createImportedImageWithComputeSharing(
				this.vulkanDevice, vkDevice, createInfo, allocator, pImage);
	}
}
