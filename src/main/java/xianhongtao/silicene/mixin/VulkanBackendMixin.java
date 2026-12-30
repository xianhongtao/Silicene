package xianhongtao.silicene.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import org.lwjgl.PointerBuffer;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import xianhongtao.silicene.vulkan.VulkanPriorityHelper;

@Mixin(VulkanBackend.class)
public abstract class VulkanBackendMixin {
	@Redirect(
			method =
					"createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lorg/lwjgl/vulkan/VK12;vkCreateDevice(Lorg/lwjgl/vulkan/VkPhysicalDevice;Lorg/lwjgl/vulkan/VkDeviceCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Lorg/lwjgl/PointerBuffer;)I"))
	private static int silicene$createDeviceWithQueuePriority(
			VkPhysicalDevice physicalDevice,
			VkDeviceCreateInfo createInfo,
			VkAllocationCallbacks allocator,
			PointerBuffer pDevice) {
		return VulkanPriorityHelper.createDeviceWithComputePriority(physicalDevice, createInfo, allocator, pDevice);
	}
}
