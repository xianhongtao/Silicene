package xianhongtao.silicene.mixin.accessor;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(VulkanGpuSurface.class)
public interface VulkanGpuSurfaceAccessor {
	@Accessor("presentQueue")
	VkQueue silicene$getPresentQueue();

	@Accessor("swapchain")
	long silicene$getSwapchain();

	@Accessor("swapchainWidth")
	int silicene$getSwapchainWidth();

	@Accessor("swapchainHeight")
	int silicene$getSwapchainHeight();

	@Accessor("swapchainImageFormat")
	int silicene$getSwapchainImageFormat();

	@Accessor("swapchainImages")
	LongList silicene$getSwapchainImages();

	@Accessor("swapchainOutOfDate")
	boolean silicene$isSwapchainOutOfDate();
}
