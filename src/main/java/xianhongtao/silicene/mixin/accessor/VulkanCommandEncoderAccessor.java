package xianhongtao.silicene.mixin.accessor;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(VulkanCommandEncoder.class)
public interface VulkanCommandEncoderAccessor {
	@Accessor("submitSemaphore")
	long silicene$getSubmitSemaphore();

	@Accessor("currentSubmitIndex")
	long silicene$getCurrentSubmitIndex();
}
