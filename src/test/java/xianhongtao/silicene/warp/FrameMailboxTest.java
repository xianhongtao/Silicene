package xianhongtao.silicene.warp;

import org.junit.jupiter.api.Test;
import xianhongtao.silicene.camera.CameraPose;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FrameMailboxTest {
	private static final CameraPose POSE_EPOCH_1 =
			new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L, 0.0, 0.0, 0.0, null, null, 1L);
	private static final CameraPose POSE_EPOCH_2 =
			new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 2L, 2L, 10.0, 0.0, 0.0, null, null, 2L);

	@Test
	void pendingSlotPromotesToReadyOnlyWhenTimelineCompletes() {
		FrameMailbox mailbox = new FrameMailbox();
		int w = mailbox.acquireWriteSlot();
		assertEquals(0, w);

		mailbox.publishSlot(w, POSE_EPOCH_1, 10L, 1920, 1080, true, false, false);
		assertEquals(-1, mailbox.acquireLatestCompletedSlot(val -> val <= 9L));

		int r = mailbox.acquireLatestCompletedSlot(val -> val <= 10L);
		assertEquals(w, r);
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(r).state.get());

		mailbox.releaseReadSlot(r);
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(r).state.get());
	}

	@Test
	void producerStealsOldestReadySlotWhilePreservingLatestTwoAndReading() {
		FrameMailbox mailbox = new FrameMailbox();
		int[] slots = new int[FrameMailbox.SLOT_COUNT];
		for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
			slots[i] = mailbox.acquireWriteSlot();
			mailbox.publishSlot(slots[i], POSE_EPOCH_1, i + 1L, 1280, 720, false, false, false);
		}

		// Consumer marks all complete and holds the newest slot.
		int newest = slots[FrameMailbox.SLOT_COUNT - 1];
		int reading = mailbox.acquireLatestCompletedSlot(val -> true);
		assertEquals(newest, reading);

		// Producer must reclaim slots[0] (oldest READY), never newest (READING).
		int next = mailbox.acquireWriteSlot();
		assertEquals(slots[0], next);
		assertEquals(
				FrameMailbox.SlotState.READING, mailbox.getSlot(newest).state.get());
	}

	@Test
	void hasAnyCompletedSlotAndAcquireWriteSlotPromoteCompletedPendingSlots() {
		FrameMailbox mailbox = new FrameMailbox();
		int[] slots = new int[FrameMailbox.SLOT_COUNT];
		for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
			slots[i] = mailbox.acquireWriteSlot();
			mailbox.publishSlot(slots[i], POSE_EPOCH_1, i + 1L, 1280, 720, false, false, false);
		}

		assertFalse(mailbox.hasAnyCompletedSlot(val -> val <= 0L));
		assertEquals(-1, mailbox.acquireWriteSlot(val -> val <= 0L));

		// Only 2 READY slots (slots[0], slots[1]) -> preserved for current + history, cannot reclaim yet.
		assertTrue(mailbox.hasAnyCompletedSlot(val -> val <= 2L));
		assertEquals(-1, mailbox.acquireWriteSlot(val -> val <= 2L));

		// 3 READY slots -> oldest (slots[0]) is reclaimed while slots[1] and slots[2] remain READY.
		int reclaimed = mailbox.acquireWriteSlot(val -> val <= 3L);
		assertEquals(slots[0], reclaimed);
		assertEquals(
				FrameMailbox.SlotState.READY, mailbox.getSlot(slots[1]).state.get());
		assertEquals(
				FrameMailbox.SlotState.READY, mailbox.getSlot(slots[2]).state.get());
	}

	@Test
	void acquireLatestPairLocksCurrentAndSameEpochHistoryOnly() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE_EPOCH_1, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE_EPOCH_1, 2L, 1280, 720, false, false, false);

		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		assertEquals(s1, pair[0]);
		assertEquals(s0, pair[1]);
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s0).state.get());
		mailbox.releaseReadPair(pair[0], pair[1]);

		// Publish a new epoch slot: history from old epoch must NOT be paired.
		int s2 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s2, POSE_EPOCH_2, 3L, 1280, 720, false, false, false);
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		assertEquals(s2, pair[0]);
		assertEquals(-1, pair[1]);
		mailbox.releaseReadPair(pair[0], pair[1]);
	}

	@Test
	void resetAllRestoresEverySlotToFree() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE_EPOCH_1, 5L, 800, 600, true, false, true);

		mailbox.resetAll();
		for (int i = 0; i < FrameMailbox.SLOT_COUNT; i++) {
			assertEquals(FrameMailbox.SlotState.FREE, mailbox.getSlot(i).state.get());
			assertEquals(0L, mailbox.getSlot(i).sequence);
		}
		assertEquals(0L, mailbox.getLatestPublishedTimelineValue());
	}
}
