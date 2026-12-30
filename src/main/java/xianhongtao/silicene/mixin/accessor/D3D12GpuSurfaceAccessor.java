package xianhongtao.silicene.mixin.accessor;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandAllocator;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Fence;
import com.mojang.renderpearl.util.dx.d3d12.D3D12GraphicsCommandList;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Resource;
import com.mojang.renderpearl.util.dx.dxgi.DXGISwapchain3;
import it.unimi.dsi.fastutil.longs.LongList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(D3D12GpuSurface.class)
public interface D3D12GpuSurfaceAccessor {
	@Accessor("commandQueue")
	D3D12CommandQueue silicene$getCommandQueue();

	@Accessor("fence")
	D3D12Fence silicene$getFence();

	@Accessor("fenceValue")
	long silicene$getFenceValue();

	@Accessor("fenceValue")
	void silicene$setFenceValue(long value);

	@Accessor("vkImportedSemaphore")
	long silicene$getVkImportedSemaphore();

	@Accessor("blitModeActive")
	boolean silicene$isBlitModeActive();

	@Accessor("swapchain")
	DXGISwapchain3 silicene$getSwapchain();

	@Accessor("dxgiSwapchainImages")
	List<D3D12Resource> silicene$getDxgiSwapchainImages();

	@Accessor("d3dBlitTargets")
	List<D3D12Resource> silicene$getD3dBlitTargets();

	@Accessor("vkImportedImages")
	LongList silicene$getVkImportedImages();

	@Accessor("swapchainWidth")
	int silicene$getSwapchainWidth();

	@Accessor("swapchainHeight")
	int silicene$getSwapchainHeight();

	@Accessor("mode")
	GpuSurface.PresentMode silicene$getMode();

	@Accessor("allocators")
	List<D3D12CommandAllocator> silicene$getAllocators();

	@Accessor("commandList")
	D3D12GraphicsCommandList silicene$getCommandList();
}
