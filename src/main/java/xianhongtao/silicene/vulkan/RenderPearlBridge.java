package xianhongtao.silicene.vulkan;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.mojang.renderpearl.frontend.FrontendGpuSurface;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import xianhongtao.silicene.mixin.accessor.FrontendGpuDeviceAccessor;
import xianhongtao.silicene.mixin.accessor.FrontendGpuSurfaceAccessor;
import xianhongtao.silicene.mixin.accessor.VulkanCommandEncoderAccessor;

import java.nio.LongBuffer;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

public final class RenderPearlBridge {
	/**
	 * Shared mutex serializing VkQueue submissions and vkQueuePresentKHR across the MC main thread
	 * and the async reprojection thread, as required by Vulkan external synchronization rules.
	 */
	public static final ReentrantLock QUEUE_LOCK = new ReentrantLock();

	private RenderPearlBridge() {}

	public static Optional<VulkanDevice> getVulkanDevice() {
		GpuDevice device = RenderSystem.tryGetDevice();
		if (device instanceof FrontendGpuDevice frontendDevice) {
			GpuDeviceBackend backend = ((FrontendGpuDeviceAccessor) frontendDevice).silicene$getBackend();
			if (backend instanceof VulkanDevice vulkanDevice) {
				return Optional.of(vulkanDevice);
			}
		}
		return Optional.empty();
	}

	public static boolean isVulkanBackend() {
		return getVulkanDevice().isPresent();
	}

	public static Optional<VulkanGpuSurface> getVulkanSurface(GpuSurface surface) {
		if (surface instanceof FrontendGpuSurface frontendSurface) {
			GpuSurfaceBackend backend = ((FrontendGpuSurfaceAccessor) frontendSurface).silicene$getBackend();
			if (backend instanceof VulkanGpuSurface vulkanSurface) {
				return Optional.of(vulkanSurface);
			}
		}
		return Optional.empty();
	}

	public static Optional<D3D12GpuSurface> getD3D12Surface(GpuSurface surface) {
		if (surface instanceof FrontendGpuSurface frontendSurface) {
			GpuSurfaceBackend backend = ((FrontendGpuSurfaceAccessor) frontendSurface).silicene$getBackend();
			if (backend instanceof D3D12GpuSurface d3d12Surface) {
				return Optional.of(d3d12Surface);
			}
		}
		return Optional.empty();
	}

	public static boolean isSupportedAsyncSurface(GpuSurface surface) {
		return getD3D12Surface(surface).isPresent() || getVulkanSurface(surface).isPresent();
	}

	public static Optional<VulkanCommandEncoder> getVulkanCommandEncoder(CommandEncoder encoder) {
		if (encoder instanceof FrontendCommandEncoder frontendEncoder) {
			CommandEncoderBackend backend = frontendEncoder.backend();
			if (backend instanceof VulkanCommandEncoder vulkanEncoder) {
				return Optional.of(vulkanEncoder);
			}
		}
		return Optional.empty();
	}

	public static long getTimelineSemaphore(VulkanCommandEncoder encoder) {
		return ((VulkanCommandEncoderAccessor) encoder).silicene$getSubmitSemaphore();
	}

	public static long getCurrentSubmitIndex(VulkanCommandEncoder encoder) {
		return ((VulkanCommandEncoderAccessor) encoder).silicene$getCurrentSubmitIndex();
	}

	public static long queryTimelineCounter(VulkanDevice device, long timelineSemaphore) {
		if (device == null || timelineSemaphore == 0L) {
			return 0L;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer pValue = stack.mallocLong(1);
			int res = VK12.vkGetSemaphoreCounterValue(device.vkDevice(), timelineSemaphore, pValue);
			if (res != VK10.VK_SUCCESS) {
				return 0L;
			}
			return pValue.get(0);
		}
	}

	public static long getVkImage(GpuTexture texture) {
		if (texture instanceof VulkanGpuTexture vulkanTexture) {
			return vulkanTexture.vkImage();
		}
		return 0L;
	}

	public static long getVkImageView(GpuTextureView view) {
		if (view instanceof VulkanGpuTextureView vulkanView) {
			return vulkanView.vkImageView();
		}
		return 0L;
	}
}
