package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SerializedQueueTest {

	@Test
	void sharedQueueAcquiresLockDuringSubmitAndPresent() {
		ReentrantLock lock = new ReentrantLock();
		SerializedQueue queue = new SerializedQueue(null, false, true, lock);
		AtomicBoolean heldOnSubmit = new AtomicBoolean(false);
		AtomicBoolean heldOnPresent = new AtomicBoolean(false);

		queue.executeSubmit(
				true,
				() -> {
					heldOnSubmit.set(lock.isHeldByCurrentThread());
					return VK10.VK_SUCCESS;
				},
				"testSubmit");
		assertTrue(heldOnSubmit.get());
		assertFalse(lock.isHeldByCurrentThread());

		int res = queue.executePresent(true, () -> {
			heldOnPresent.set(lock.isHeldByCurrentThread());
			return VK10.VK_SUCCESS;
		});
		assertEquals(VK10.VK_SUCCESS, res);
		assertTrue(heldOnPresent.get());
		assertFalse(lock.isHeldByCurrentThread());
	}

	@Test
	void dedicatedQueueSkipsSharedLock() {
		ReentrantLock lock = new ReentrantLock();
		SerializedQueue queue = new SerializedQueue(null, true, false, lock);
		AtomicBoolean held = new AtomicBoolean(true);

		queue.executeSubmit(
				false,
				() -> {
					held.set(lock.isHeldByCurrentThread());
					return VK10.VK_SUCCESS;
				},
				"testDedicatedSubmit");
		assertFalse(held.get());
	}

	@Test
	void deviceLostTripsCircuitBreakerAndBlocksSubsequentSubmissions() {
		ReentrantLock lock = new ReentrantLock();
		SerializedQueue queue = new SerializedQueue(null, false, true, lock);
		AtomicInteger calls = new AtomicInteger(0);

		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> queue.executeSubmit(
						true,
						() -> {
							calls.incrementAndGet();
							return VK10.VK_ERROR_DEVICE_LOST;
						},
						"submitLost"));
		assertTrue(queue.isDeviceLost());
		assertEquals(1, calls.get());
		assertFalse(lock.isHeldByCurrentThread());

		// Subsequent submit and present fail fast without invoking the native op again.
		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> queue.executeSubmit(
						true,
						() -> {
							calls.incrementAndGet();
							return VK10.VK_SUCCESS;
						},
						"submitAfterLost"));
		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> queue.executePresent(true, () -> {
					calls.incrementAndGet();
					return VK10.VK_SUCCESS;
				}));
		assertThrows(
				SerializedQueue.DeviceLostException.class,
				() -> queue.executeAcquire(() -> {
					calls.incrementAndGet();
					return VK10.VK_SUCCESS;
				}));
		assertEquals(1, calls.get());

		// Reset clears the circuit-breaker for a recreated device.
		queue.resetDeviceLost();
		assertFalse(queue.isDeviceLost());
		queue.executeSubmit(
				true,
				() -> {
					calls.incrementAndGet();
					return VK10.VK_SUCCESS;
				},
				"submitAfterReset");
		assertEquals(2, calls.get());
	}
}
