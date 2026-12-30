package xianhongtao.silicene.state;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ReprojectionLifecycleManagerTest {
	private final ReprojectionLifecycleManager lifecycle = new ReprojectionLifecycleManager();
	private final AtomicInteger drains = new AtomicInteger();

	ReprojectionLifecycleManagerTest() {
		lifecycle.setDrainCallback(drains::incrementAndGet);
		lifecycle.setVulkanBackendAvailable(true);
	}

	@Test
	void attachingBeforeActivationSkipsDrain() {
		lifecycle.onLevelAttached();
		assertEquals(ReprojectionState.INACTIVE, lifecycle.getState());
		assertEquals(0, drains.get());

		lifecycle.onFrameCompleted(true, true);
		assertTrue(lifecycle.isActive());
	}

	@Test
	void windowCloseDrainsBeforeDisconnectAndIgnoresNestedCleanup() {
		lifecycle.onFrameCompleted(true, true);
		assertTrue(lifecycle.isActive());
		lifecycle.requestReset(ResetReason.SHUTDOWN);
		assertEquals(ReprojectionState.SHUTDOWN, lifecycle.getState());
		assertEquals(1, drains.get());

		lifecycle.onLevelAttached();
		lifecycle.onFrameCompleted(true, true);
		assertEquals(ReprojectionState.SHUTDOWN, lifecycle.getState());
		lifecycle.requestReset(ResetReason.DISCONNECT);
		lifecycle.onFrameCompleted(true, false);
		lifecycle.requestReset(ResetReason.SHUTDOWN);
		assertEquals(ReprojectionState.SHUTDOWN, lifecycle.getState());
		assertEquals(1, drains.get());
	}

	@Test
	void closingFromTitleScreenMakesDisconnectTerminalWithoutAnotherDrain() {
		lifecycle.onFrameCompleted(true, true);
		lifecycle.requestReset(ResetReason.DISCONNECT);
		lifecycle.requestReset(ResetReason.SHUTDOWN);
		lifecycle.onLevelAttached();
		lifecycle.onFrameCompleted(true, true);
		assertEquals(ReprojectionState.SHUTDOWN, lifecycle.getState());
		assertEquals(1, drains.get());
	}

	@Test
	void disconnectBlocksStaleFramesUntilANewLevelIsAttached() {
		lifecycle.onFrameCompleted(true, true);
		lifecycle.requestReset(ResetReason.DISCONNECT);
		lifecycle.requestReset(ResetReason.WINDOW_RESIZE);
		lifecycle.onFrameCompleted(true, true);
		assertEquals(ReprojectionState.DISCONNECTED, lifecycle.getState());
		assertEquals(1, drains.get());

		lifecycle.onLevelAttached();
		assertEquals(ReprojectionState.INACTIVE, lifecycle.getState());
		lifecycle.onFrameCompleted(true, true);
		assertTrue(lifecycle.isActive());

		lifecycle.onLevelAttached();
		assertEquals(2, drains.get());
		lifecycle.onFrameCompleted(true, true);
		assertTrue(lifecycle.isActive());
	}
}
