package xianhongtao.silicene.mixin.accessor;

import com.mojang.renderpearl.backend.util.TransientBlockAllocator;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(VulkanTransientMemory.class)
public interface VulkanTransientMemoryAccessor {
	@Accessor("commandBuffer")
	VkCommandBuffer silicene$getCommandBuffer();

	@Accessor("commandBuffer")
	void silicene$setCommandBuffer(VkCommandBuffer commandBuffer);

	@Accessor("anyCommandRecorded")
	boolean silicene$isAnyCommandRecorded();

	@Accessor("anyCommandRecorded")
	void silicene$setAnyCommandRecorded(boolean anyCommandRecorded);

	@Accessor("gpuMappedBlockAllocator")
	TransientBlockAllocator<?> silicene$getGpuMappedBlockAllocator();
}
