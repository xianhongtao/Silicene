package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.warp.FrameMailbox;

import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FrameSlotRingTest {
	private static final CameraPose POSE =
			new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L, 0.0, 0.0, 0.0, null, null, 1L);

	@Test
	void unsubmittedActiveFrameAutomaticallyReleasesMailboxPairOnClose() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE, 2L, 1280, 720, false, false, false);

		FrameSlotRing ring = new FrameSlotRing(1);
		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));

		try (FrameSlotRing.ActiveFrame frame = ring.acquireSyntheticForTest(0, mailbox)) {
			frame.attachMailboxPair(pair[0], pair[1]);
			assertEquals(
					FrameMailbox.SlotState.READING, mailbox.getSlot(s1).state.get());
			assertEquals(
					FrameMailbox.SlotState.READING, mailbox.getSlot(s0).state.get());
			// Exit without calling markSubmitted() — simulates early return or pre-submit failure.
		}

		assertFalse(ring.hasInFlightSlot(0));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
	}

	@Test
	void submittedActiveFrameRetainsMailboxPairUntilNextAcquireOrDrain() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE, 2L, 1280, 720, false, false, false);

		FrameSlotRing ring = new FrameSlotRing(1);
		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));

		try (FrameSlotRing.ActiveFrame frame = ring.acquireSyntheticForTest(0, mailbox)) {
			frame.attachMailboxPair(pair[0], pair[1]);
			frame.markSubmitted();
		}

		assertTrue(ring.hasInFlightSlot(0));
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s0).state.get());

		// Next acquire on the same slot releases the completed submission's mailbox pair.
		try (FrameSlotRing.ActiveFrame next = ring.acquireSyntheticForTest(0, mailbox)) {
			assertFalse(ring.hasInFlightSlot(0));
			assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
			assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
		}
	}

	@Test
	void exceptionBeforeSubmitStillReleasesMailboxPair() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 1L, 1280, 720, false, false, false);

		FrameSlotRing ring = new FrameSlotRing(1);
		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));

		assertThrows(RuntimeException.class, () -> {
			try (FrameSlotRing.ActiveFrame frame = ring.acquireSyntheticForTest(0, mailbox)) {
				frame.attachMailboxPair(pair[0], pair[1]);
				throw new RuntimeException("simulated submit failure");
			}
		});

		assertFalse(ring.hasInFlightSlot(0));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
	}

	@Test
	void submitAbortsBeforeFenceResetWhenQueueIsAlreadyDeviceLost() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 1L, 1280, 720, false, false, false);

		FrameSlotRing ring = new FrameSlotRing(1);
		SerializedQueue queue = new SerializedQueue(null, false, true, new ReentrantLock());
		queue.tripDeviceLost("test");

		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));

		assertThrows(SerializedQueue.DeviceLostException.class, () -> {
			try (FrameSlotRing.ActiveFrame frame = ring.acquireSyntheticForTest(0, mailbox)) {
				frame.attachMailboxPair(pair[0], pair[1]);
				frame.submit(queue, null, "testSubmit");
			}
		});

		assertFalse(ring.hasInFlightSlot(0));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
	}

	@Test
	void fenceWaitDrainedAcceptsOnlySuccessOrDeviceLost() {
		assertTrue(FrameSlotRing.isFenceWaitDrained(VK10.VK_SUCCESS));
		assertTrue(FrameSlotRing.isFenceWaitDrained(VK10.VK_ERROR_DEVICE_LOST));
		assertFalse(FrameSlotRing.isFenceWaitDrained(VK10.VK_TIMEOUT));
		assertFalse(FrameSlotRing.isFenceWaitDrained(VK10.VK_ERROR_OUT_OF_HOST_MEMORY));
	}
}
