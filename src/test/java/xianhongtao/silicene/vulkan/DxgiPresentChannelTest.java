package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DxgiPresentChannelTest {

	@Test
	void monotonicFenceProgressionNeverRegressesWhenAccessorLags() {
		assertEquals(1L, DxgiPresentChannel.advanceFenceValue(0L, 0L));
		assertEquals(11L, DxgiPresentChannel.advanceFenceValue(10L, 5L));
		assertEquals(11L, DxgiPresentChannel.advanceFenceValue(3L, 10L));
	}

	@Test
	void fatalDeviceRemovedHresultTripsCircuitBreakerAndBlocksFurtherCalls() {
		DxgiPresentChannel channel = new DxgiPresentChannel();
		AtomicInteger calls = new AtomicInteger(0);

		assertTrue(DxgiPresentChannel.isDeviceRemovedHresult(DxgiPresentChannel.DXGI_ERROR_DEVICE_REMOVED));
		assertTrue(DxgiPresentChannel.isDeviceRemovedHresult(DxgiPresentChannel.DXGI_ERROR_DEVICE_HUNG));
		assertTrue(DxgiPresentChannel.isDeviceRemovedHresult(DxgiPresentChannel.DXGI_ERROR_DEVICE_RESET));
		assertTrue(DxgiPresentChannel.isDeviceRemovedHresult(DxgiPresentChannel.DXGI_ERROR_DRIVER_INTERNAL_ERROR));
		assertFalse(DxgiPresentChannel.isDeviceRemovedHresult(0));
		assertFalse(DxgiPresentChannel.isDeviceRemovedHresult(0x887A0001));

		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> channel.executePresent(() -> {
					calls.incrementAndGet();
					return DxgiPresentChannel.DXGI_ERROR_DEVICE_REMOVED;
				}));
		assertTrue(channel.isDeviceRemoved());
		assertEquals(1, calls.get());

		// Subsequent D3D12 wait/signal and DXGI present fail fast without invoking native ops again.
		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> channel.executeChecked("wait", () -> {
					calls.incrementAndGet();
					return 0;
				}));
		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> channel.executePresent(() -> {
					calls.incrementAndGet();
					return 0;
				}));
		assertEquals(1, calls.get());

		// Reset clears the circuit-breaker for a recreated DXGI swapchain.
		channel.reset();
		assertFalse(channel.isDeviceRemoved());
		assertEquals(0, channel.executePresent(() -> {
			calls.incrementAndGet();
			return 0;
		}));
		assertEquals(2, calls.get());
	}

	@Test
	void nonFatalNegativeHresultReturnsFromPresentAndThrowsIllegalStateOnQueueOp() {
		DxgiPresentChannel channel = new DxgiPresentChannel();
		int nonFatalError = 0x887A0001; // DXGI_ERROR_INVALID_CALL

		assertEquals(nonFatalError, channel.executePresent(() -> nonFatalError));
		assertFalse(channel.isDeviceRemoved());

		assertThrows(IllegalStateException.class, () -> channel.executeChecked("signal", () -> nonFatalError));
		assertFalse(channel.isDeviceRemoved());
	}

	@Test
	void waitAndDrainRespectDeviceRemovedCircuitBreaker() {
		DxgiPresentChannel channel = new DxgiPresentChannel();
		channel.setLastDoneFenceValueForTest(42L);

		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> channel.executePresent(() -> DxgiPresentChannel.DXGI_ERROR_DEVICE_HUNG));
		assertTrue(channel.isDeviceRemoved());

		assertThrows(SerializedQueue.DeviceLostException.class, () -> channel.waitPreviousPresent(null));

		// drainPending clears pending fence state immediately without blocking on a removed device.
		channel.drainPending(null);
		assertEquals(0L, channel.lastDoneFenceValue());
	}
}
