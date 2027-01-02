package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.vulkan.D3D12GpuSurface;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandAllocator;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Fence;
import com.mojang.renderpearl.util.dx.d3d12.D3D12GraphicsCommandList;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Resource;
import com.mojang.renderpearl.util.dx.dxgi.DXGISwapchain3;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.mixin.accessor.D3D12GpuSurfaceAccessor;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/**
 * Encapsulates D3D12/DXGI interop fence progression, command-list blit execution, and
 * DXGI device-removed circuit-breaking so callers never advance stale fence values or
 * hammer a removed/hung D3D12 device.
 */
public final class DxgiPresentChannel {
	public static final int DXGI_ERROR_DEVICE_REMOVED = 0x887A0005;
	public static final int DXGI_ERROR_DEVICE_HUNG = 0x887A0006;
	public static final int DXGI_ERROR_DEVICE_RESET = 0x887A0007;
	public static final int DXGI_ERROR_DRIVER_INTERNAL_ERROR = 0x887A0020;

	private final AtomicBoolean deviceRemoved = new AtomicBoolean(false);
	private volatile long lastDoneFenceValue;

	public boolean isDeviceRemoved() {
		return this.deviceRemoved.get();
	}

	public long lastDoneFenceValue() {
		return this.lastDoneFenceValue;
	}

	public void reset() {
		this.lastDoneFenceValue = 0L;
		this.deviceRemoved.set(false);
	}

	public static boolean isDeviceRemovedHresult(int hr) {
		return hr == DXGI_ERROR_DEVICE_REMOVED
				|| hr == DXGI_ERROR_DEVICE_HUNG
				|| hr == DXGI_ERROR_DEVICE_RESET
				|| hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR;
	}

	public long nextMonotonicFenceValue(D3D12GpuSurfaceAccessor acc) {
		long next = advanceFenceValue(acc.silicene$getFenceValue(), this.lastDoneFenceValue);
		acc.silicene$setFenceValue(next);
		return next;
	}

	static long advanceFenceValue(long accessorFenceValue, long lastTrackedFenceValue) {
		return Math.max(accessorFenceValue, lastTrackedFenceValue) + 1L;
	}

	public void waitPreviousPresent(D3D12Fence d3dFence) {
		if (this.deviceRemoved.get()) {
			throw new SerializedQueue.DeviceLostException(
					"D3D12Fence.waitValue aborted: DXGI/D3D12 device is already removed");
		}
		long prevDone = this.lastDoneFenceValue;
		if (prevDone > 0L && d3dFence != null) {
			d3dFence.waitValue(prevDone);
		}
	}

	public void drainPending(D3D12GpuSurface dxgiSurface) {
		long pending = this.lastDoneFenceValue;
		if (pending <= 0L) {
			return;
		}
		if (this.deviceRemoved.get()) {
			this.lastDoneFenceValue = 0L;
			return;
		}
		if (dxgiSurface != null) {
			D3D12Fence d3dFence = ((D3D12GpuSurfaceAccessor) dxgiSurface).silicene$getFence();
			if (d3dFence != null) {
				d3dFence.waitValue(pending);
			}
			this.lastDoneFenceValue = 0L;
		}
	}

	void setLastDoneFenceValueForTest(long value) {
		this.lastDoneFenceValue = value;
	}

	public void waitVulkanSignal(D3D12CommandQueue d3dQueue, D3D12Fence d3dFence, long signalValue) {
		executeChecked("D3D12CommandQueue.wait", () -> d3dQueue.wait(d3dFence, signalValue));
	}

	public void executeBlitIfActive(
			D3D12GpuSurfaceAccessor acc,
			List<D3D12Resource> swapImages,
			List<D3D12Resource> blitTargets,
			D3D12CommandQueue d3dQueue,
			int backBufIdx,
			int importedIdx) {
		if (!acc.silicene$isBlitModeActive()) {
			return;
		}
		List<D3D12CommandAllocator> allocators = acc.silicene$getAllocators();
		D3D12GraphicsCommandList cmdList = acc.silicene$getCommandList();
		if (allocators != null && backBufIdx < allocators.size() && cmdList != null) {
			D3D12CommandAllocator allocator = allocators.get(backBufIdx);
			allocator.reset();
			cmdList.reset(allocator);
			cmdList.copyResource(swapImages.get(backBufIdx), blitTargets.get(importedIdx));
			cmdList.end();
			d3dQueue.executeCommandList(cmdList);
		}
	}

	public long signalPresentDone(D3D12GpuSurfaceAccessor acc, D3D12CommandQueue d3dQueue, D3D12Fence d3dFence) {
		long doneVal = nextMonotonicFenceValue(acc);
		executeChecked("D3D12CommandQueue.signal", () -> d3dQueue.signal(d3dFence, doneVal));
		this.lastDoneFenceValue = doneVal;
		return doneVal;
	}

	public int present(DXGISwapchain3 swapchain, GpuSurface.PresentMode mode) {
		return executePresent(() -> presentRaw(swapchain, mode));
	}

	void executeChecked(String opName, IntSupplier hresultOp) {
		if (this.deviceRemoved.get()) {
			throw new SerializedQueue.DeviceLostException(opName + " aborted: DXGI/D3D12 device is already removed");
		}
		int hr = hresultOp.getAsInt();
		if (hr < 0) {
			if (isDeviceRemovedHresult(hr)) {
				tripDeviceRemoved(opName, hr);
				throw new SerializedQueue.DeviceLostException(
						opName + " failed: fatal DXGI/D3D12 HRESULT=0x" + Integer.toHexString(hr));
			}
			throw new IllegalStateException(opName + " failed: HRESULT=0x" + Integer.toHexString(hr));
		}
	}

	int executePresent(IntSupplier presentOp) {
		if (this.deviceRemoved.get()) {
			throw new SerializedQueue.DeviceLostException("DXGI Present aborted: DXGI/D3D12 device is already removed");
		}
		int hr = presentOp.getAsInt();
		if (hr < 0 && isDeviceRemovedHresult(hr)) {
			tripDeviceRemoved("DXGI Present", hr);
			throw new SerializedQueue.DeviceLostException(
					"DXGI Present failed: fatal HRESULT=0x" + Integer.toHexString(hr));
		}
		return hr;
	}

	private void tripDeviceRemoved(String context, int hr) {
		if (this.deviceRemoved.compareAndSet(false, true)) {
			Silicene.LOGGER.error(
					"Fatal DXGI/D3D12 device loss (HRESULT=0x{}) detected during {}; tripping async present circuit-breaker.",
					Integer.toHexString(hr),
					context);
		}
	}

	private static int presentRaw(DXGISwapchain3 swapchain, GpuSurface.PresentMode mode) {
		if (mode == GpuSurface.PresentMode.IMMEDIATE) {
			return swapchain.present(0, 512);
		}
		if (mode == GpuSurface.PresentMode.MAILBOX) {
			return swapchain.present(1, 4);
		}
		return swapchain.present(1, 0);
	}
}
