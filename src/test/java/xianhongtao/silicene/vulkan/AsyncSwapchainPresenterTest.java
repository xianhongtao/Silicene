package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.warp.FrameMailbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AsyncSwapchainPresenterTest {
	private static final CameraPose POSE_EPOCH_1 =
			new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L, 0.0, 0.0, 0.0, null, null, 1L);

	@Test
	void delayedReleaseKeepsSlotsInReadingUntilFenceCompletes() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE_EPOCH_1, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE_EPOCH_1, 2L, 1280, 720, false, false, false);

		AsyncSwapchainPresenter presenter = new AsyncSwapchainPresenter(1);
		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		assertEquals(s1, pair[0]);
		assertEquals(s0, pair[1]);

		// Simulate successful vkQueueSubmit: slots remain READING until next frame's fence completes.
		AsyncSwapchainPresenter.InFlightSlotTracker tracker = new AsyncSwapchainPresenter.InFlightSlotTracker(1);
		tracker.recordSubmitted(0, pair[0], pair[1]);
		assertTrue(tracker.hasInFlight(0));
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s0).state.get());

		// Producer filling all remaining slots cannot overwrite the in-flight READING pair.
		for (int i = 0; i < FrameMailbox.SLOT_COUNT - 2; i++) {
			int w = mailbox.acquireWriteSlot();
			assertTrue(w >= 0 && w != s0 && w != s1);
			mailbox.publishSlot(w, POSE_EPOCH_1, 3L + i, 1280, 720, false, false, false);
		}
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s0).state.get());

		// Simulate next frame after vkWaitForFences(frameFence) completes.
		assertTrue(tracker.releaseFrameSlot(0, mailbox));
		assertFalse(tracker.hasInFlight(0));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
		assertFalse(presenter.hasInFlightSlot(0));
	}

	@Test
	void multipleFramesInFlightReleaseIndependently() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE_EPOCH_1, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE_EPOCH_1, 2L, 1280, 720, false, false, false);

		AsyncSwapchainPresenter.InFlightSlotTracker tracker = new AsyncSwapchainPresenter.InFlightSlotTracker(2);
		int[] pair0 = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair0));
		tracker.recordSubmitted(0, pair0[0], pair0[1]);

		int s2 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s2, POSE_EPOCH_1, 3L, 1280, 720, false, false, false);
		int[] pair1 = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair1));
		assertEquals(s2, pair1[0]);
		assertEquals(-1, pair1[1]);
		tracker.recordSubmitted(1, pair1[0], pair1[1]);

		// Completing frame slot 0 only releases s1 and s0; frame slot 1's s2 stays READING.
		assertTrue(tracker.releaseFrameSlot(0, mailbox));
		assertFalse(tracker.hasInFlight(0));
		assertTrue(tracker.hasInFlight(1));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
		assertEquals(FrameMailbox.SlotState.READING, mailbox.getSlot(s2).state.get());

		// Completing frame slot 1 releases s2.
		assertTrue(tracker.releaseFrameSlot(1, mailbox));
		assertFalse(tracker.hasInFlight(1));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s2).state.get());
	}

	@Test
	void failedOrEarlyReturnBeforeSubmitReleasesImmediatelyWithoutLeak() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE_EPOCH_1, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE_EPOCH_1, 2L, 1280, 720, false, false, false);

		AsyncSwapchainPresenter.InFlightSlotTracker tracker = new AsyncSwapchainPresenter.InFlightSlotTracker(1);

		// Case 1: Early return before vkQueueSubmit (e.g. missing pose or NEEDS_RESET).
		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		boolean submitted = false;
		try {
			// Early return path without submitting.
		} finally {
			if (!submitted) {
				mailbox.releaseReadPair(pair[0], pair[1]);
			}
		}
		assertFalse(tracker.hasInFlight(0));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());

		// Case 2: Exception thrown before/during vkQueueSubmit.
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		assertThrows(IllegalStateException.class, () -> {
			boolean didSubmit = false;
			try {
				throw new IllegalStateException("vkQueueSubmit failed");
			} finally {
				if (!didSubmit) {
					mailbox.releaseReadPair(pair[0], pair[1]);
				}
			}
		});
		assertFalse(tracker.hasInFlight(0));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
	}

	@Test
	void drainReleasesAllResidualInFlightSlotsAndIsIdempotent() {
		FrameMailbox mailbox = new FrameMailbox();
		int s0 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s0, POSE_EPOCH_1, 1L, 1280, 720, false, false, false);
		int s1 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s1, POSE_EPOCH_1, 2L, 1280, 720, false, false, false);

		AsyncSwapchainPresenter.InFlightSlotTracker tracker = new AsyncSwapchainPresenter.InFlightSlotTracker(2);
		int[] pair = new int[2];
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		tracker.recordSubmitted(0, pair[0], pair[1]);

		int s2 = mailbox.acquireWriteSlot();
		mailbox.publishSlot(s2, POSE_EPOCH_1, 3L, 1280, 720, false, false, false);
		assertTrue(mailbox.acquireLatestPair(val -> true, pair));
		tracker.recordSubmitted(1, pair[0], pair[1]);

		assertEquals(2, tracker.releaseAll(mailbox));
		assertFalse(tracker.hasInFlight(0));
		assertFalse(tracker.hasInFlight(1));
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s0).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s1).state.get());
		assertEquals(FrameMailbox.SlotState.READY, mailbox.getSlot(s2).state.get());

		// Second drain is a no-op.
		assertEquals(0, tracker.releaseAll(mailbox));
	}

	@Test
	void selectRenderFinishedSemaphoreIndexesBySwapchainImageIndex() {
		long[] semaphores = new long[] {101L, 202L, 303L};
		assertEquals(101L, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(semaphores, 0));
		assertEquals(202L, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(semaphores, 1));
		assertEquals(303L, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(semaphores, 2));
		assertEquals(VK10.VK_NULL_HANDLE, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(semaphores, -1));
		assertEquals(VK10.VK_NULL_HANDLE, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(semaphores, 3));
		assertEquals(VK10.VK_NULL_HANDLE, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(null, 0));
		assertEquals(VK10.VK_NULL_HANDLE, AsyncSwapchainPresenter.selectRenderFinishedSemaphore(new long[0], 0));
	}
}
