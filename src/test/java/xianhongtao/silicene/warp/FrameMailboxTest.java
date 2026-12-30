package xianhongtao.silicene.warp;

import org.junit.jupiter.api.Test;
import xianhongtao.silicene.camera.CameraPose;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FrameMailboxTest {
	private static final CameraPose POSE = new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L);

	@Test
	void pendingSlotPromotesToReadyOnlyWhenTimelineCompletes() {
		FrameMailbox mailbox = new FrameMailbox();
		int w = mailbox.acquireWriteSlot();
		assertEquals(0, w);

		mailbox.publishSlot(w, POSE, 10L, 1920, 1080, true, false, false);
		assertEquals(-1, mailbox.acquireLatestCompletedSlot(val -> val <= 9L));

		int r = mailbox.acquireLatestCompletedSlot(val -> val <= 10L);
		assertEquals(w, r);
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(r).state.get());

		mailbox.releaseReadSlot(r);
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(r).state.get());
	}

	@Test
	void producerStealsOldestReadySlotWhilePreservingLatestAndReading() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE, 2L, 1280, 720, false, false, false);
		int s2 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s2, POSE, 3L, 1280, 720, false, false, false);
		int s3 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s3, POSE, 4L, 1280, 720, false, false, false);

		// Consumer marks all complete and holds the newest slot (s3).
		int reading = mailbox.acquireLatestCompletedSlot(val -> true);
		assertEquals(s3, reading);

		// Producer must reclaim s0 (oldest READY), never s3 (READING).
		int next = mailbox.acquireWriteSlot();
		assertEquals(s0, next);
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s3).state.get());
	}

	@Test
	void hasAnyCompletedSlotAndAcquireWriteSlotPromoteCompletedPendingSlots() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE, 2L, 1280, 720, false, false, false);
		int s2 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s2, POSE, 3L, 1280, 720, false, false, false);
		int s3 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s3, POSE, 4L, 1280, 720, false, false, false);

		assertEquals(false, mailbox.hasAnyCompletedSlot(val -> val <= 0L));
		assertEquals(-1, mailbox.acquireWriteSlot(val -> val <= 0L));

		assertTrue(mailbox.hasAnyCompletedSlot(val -> val <= 2L));
		// s0 and s1 are now READY; producer reclaims oldest (s0) while keeping s1 intact.
		int reclaimed = mailbox.acquireWriteSlot(val -> val <= 2L);
		assertEquals(s0, reclaimed);
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
	}

	@Test
	void resetAllRestoresEverySlotToFree() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE, 5L, 800, 600, true, false, true);

		mailbox.resetAll();
		for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
			assertEquals(FrameMailbox.SlotState.FREE, mailbox.getSlot(i).state.get());
			assertEquals(0L, mailbox.getSlot(i).sequence);
		}
		assertTrue(mailbox.getLatestPublishedTimelineValue() == 0L);
	}
}
