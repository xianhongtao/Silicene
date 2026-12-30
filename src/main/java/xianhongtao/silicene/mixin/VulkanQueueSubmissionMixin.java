package xianhongtao.silicene.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import org.spongepowered.asm.mixin.Mixin;
import xianhongtao.silicene.vulkan.RenderPearlBridge;

@Mixin(VulkanQueue.Submission.class)
public abstract class VulkanQueueSubmissionMixin {
	@WrapMethod(method = "close")
	private void silicene$serializeQueueSubmit(Operation<Void> original) {
		RenderPearlBridge.QUEUE_LOCK.lock();
		try {
			original.call();
		} finally {
			RenderPearlBridge.QUEUE_LOCK.unlock();
		}
	}
}
