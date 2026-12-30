package xianhongtao.silicene.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import xianhongtao.silicene.vulkan.VulkanPriorityHelper;

import java.nio.LongBuffer;

@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceMixin {
	@Shadow
	@Final
	private VulkanDevice device;

	@Shadow
	@Final
	private long surface;

	@Redirect(
			method = "configure",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
	private int silicene$createSwapchainWithComputeSharing(
			VkDevice vkDevice,
			VkSwapchainCreateInfoKHR createInfo,
			VkAllocationCallbacks allocator,
			LongBuffer pSwapchain) {
		return VulkanPriorityHelper.createSwapchainWithComputeSharing(
				this.device, this.surface, vkDevice, createInfo, allocator, pSwapchain);
	}
}
