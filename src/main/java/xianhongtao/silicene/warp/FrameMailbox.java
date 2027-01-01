package xianhongtao.silicene.warp;

import xianhongtao.silicene.camera.CameraPose;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongPredicate;

public final class FrameMailbox {
	public static final int SLOT_COUNT = 6;

	public enum SlotState {
		FREE,
		WRITING,
		GPU_PENDING,
		READY,
		READING
	}

	public static final class Slot {
		public final int index;
		public final AtomicReference<SlotState> state = new AtomicReference<>(SlotState.FREE);

		public volatile CameraPose renderPose;
		public volatile long timelineTargetValue;
		public volatile long sequence;
		public volatile long continuityEpoch;
		public volatile int width;
		public volatile int height;
		public volatile int worldWidth;
		public volatile int worldHeight;
		public volatile int cropOffsetX;
		public volatile int cropOffsetY;
		public volatile float overscanScaleX = 1.0f;
		public volatile float overscanScaleY = 1.0f;
		public volatile boolean hasHud;
		public volatile boolean hasHand;
		public volatile boolean hasHandMask;
		public volatile boolean hasDepth;

		public volatile long worldImage;
		public volatile long worldAllocation;
		public volatile long worldImageView;
		public volatile long hudImage;
		public volatile long hudAllocation;
		public volatile long hudImageView;
		public volatile long handMaskImage;
		public volatile long handMaskAllocation;
		public volatile long handMaskImageView;
		public volatile long worldDepthImage;
		public volatile long worldDepthAllocation;
		public volatile long worldDepthImageView;

		public Slot(int index) {
			this.index = index;
		}

		void clearMetadata() {
			this.renderPose = null;
			this.timelineTargetValue = 0L;
			this.sequence = 0L;
			this.continuityEpoch = 0L;
			this.width = 0;
			this.height = 0;
			this.worldWidth = 0;
			this.worldHeight = 0;
			this.cropOffsetX = 0;
			this.cropOffsetY = 0;
			this.overscanScaleX = 1.0f;
			this.overscanScaleY = 1.0f;
			this.hasHud = false;
			this.hasHand = false;
			this.hasHandMask = false;
			this.hasDepth = false;
		}
	}

	private final Slot[] slots = new Slot[SLOT_COUNT];
	private final AtomicLong nextSequence = new AtomicLong();
	private final AtomicLong latestPublishedTimelineValue = new AtomicLong();

	public FrameMailbox() {
		for (int i = 0; i < SLOT_COUNT; i++) {
			this.slots[i] = new Slot(i);
		}
	}

	public Slot getSlot(int index) {
		return this.slots[index];
	}

	public long getLatestPublishedTimelineValue() {
		return this.latestPublishedTimelineValue.get();
	}

	private void promoteCompletedSlots(LongPredicate isTimelineComplete) {
		if (isTimelineComplete == null) {
			return;
		}
		for (Slot slot : this.slots) {
			if (slot.state.get() == SlotState.GPU_PENDING && isTimelineComplete.test(slot.timelineTargetValue)) {
				slot.state.compareAndSet(SlotState.GPU_PENDING, SlotState.READY);
			}
		}
	}

	public int acquireWriteSlot(LongPredicate isTimelineComplete) {
		promoteCompletedSlots(isTimelineComplete);
		return acquireWriteSlot();
	}

	public int acquireWriteSlot() {
		for (Slot slot : this.slots) {
			if (slot.state.compareAndSet(SlotState.FREE, SlotState.WRITING)) {
				return slot.index;
			}
		}

		// Preserve the two highest-sequence READY slots so the consumer has both current and history frames.
		long maxReadySeq = Long.MIN_VALUE;
		long secondReadySeq = Long.MIN_VALUE;
		int readyCount = 0;
		for (Slot slot : this.slots) {
			if (slot.state.get() == SlotState.READY) {
				readyCount++;
				long seq = slot.sequence;
				if (seq > maxReadySeq) {
					secondReadySeq = maxReadySeq;
					maxReadySeq = seq;
				} else if (seq > secondReadySeq) {
					secondReadySeq = seq;
				}
			}
		}

		if (readyCount >= 3) {
			while (true) {
				Slot oldest = null;
				long oldestSeq = Long.MAX_VALUE;
				for (Slot slot : this.slots) {
					if (slot.state.get() == SlotState.READY
							&& slot.sequence < secondReadySeq
							&& slot.sequence < oldestSeq) {
						oldest = slot;
						oldestSeq = slot.sequence;
					}
				}
				if (oldest == null) {
					break;
				}
				if (oldest.state.compareAndSet(SlotState.READY, SlotState.WRITING)) {
					return oldest.index;
				}
			}
		}

		return -1;
	}

	public void publishSlot(
			int slotIndex,
			CameraPose renderPose,
			long timelineTargetValue,
			int width,
			int height,
			boolean hasHud,
			boolean hasHand,
			boolean hasHandMask) {
		publishSlot(
				slotIndex,
				renderPose,
				timelineTargetValue,
				width,
				height,
				width,
				height,
				0,
				0,
				1.0f,
				1.0f,
				hasHud,
				hasHand,
				hasHandMask,
				false);
	}

	public void publishSlot(
			int slotIndex,
			CameraPose renderPose,
			long timelineTargetValue,
			int outputWidth,
			int outputHeight,
			int worldWidth,
			int worldHeight,
			int cropOffsetX,
			int cropOffsetY,
			float overscanScaleX,
			float overscanScaleY,
			boolean hasHud,
			boolean hasHand,
			boolean hasHandMask,
			boolean hasDepth) {
		Slot slot = this.slots[slotIndex];
		slot.renderPose = renderPose;
		slot.continuityEpoch = renderPose != null ? renderPose.continuityEpoch() : 0L;
		slot.timelineTargetValue = timelineTargetValue;
		slot.width = outputWidth;
		slot.height = outputHeight;
		slot.worldWidth = worldWidth;
		slot.worldHeight = worldHeight;
		slot.cropOffsetX = cropOffsetX;
		slot.cropOffsetY = cropOffsetY;
		slot.overscanScaleX = overscanScaleX;
		slot.overscanScaleY = overscanScaleY;
		slot.hasHud = hasHud;
		slot.hasHand = hasHand;
		slot.hasHandMask = hasHandMask;
		slot.hasDepth = hasDepth;
		slot.sequence = this.nextSequence.incrementAndGet();

		if (timelineTargetValue > 0L) {
			this.latestPublishedTimelineValue.accumulateAndGet(timelineTargetValue, Math::max);
			slot.state.set(SlotState.GPU_PENDING);
		} else {
			slot.state.set(SlotState.READY);
		}
	}

	public void abortWriteSlot(int slotIndex) {
		this.slots[slotIndex].state.compareAndSet(SlotState.WRITING, SlotState.FREE);
	}

	public boolean hasAnyCompletedSlot(LongPredicate isTimelineComplete) {
		promoteCompletedSlots(isTimelineComplete);
		for (Slot slot : this.slots) {
			if (slot.state.get() == SlotState.READY) {
				return true;
			}
		}
		return false;
	}

	public int acquireLatestCompletedSlot(LongPredicate isTimelineComplete) {
		promoteCompletedSlots(isTimelineComplete);

		while (true) {
			Slot best = null;
			long bestSeq = Long.MIN_VALUE;
			for (Slot slot : this.slots) {
				if (slot.state.get() == SlotState.READY) {
					long seq = slot.sequence;
					if (seq > bestSeq) {
						bestSeq = seq;
						best = slot;
					}
				}
			}
			if (best == null) {
				return -1;
			}
			if (best.state.compareAndSet(SlotState.READY, SlotState.READING)) {
				return best.index;
			}
		}
	}

	/**
	 * Atomically acquires the latest completed slot ({@code outPair[0]}) and, if available,
	 * the most recent earlier completed slot from the same {@code continuityEpoch} ({@code outPair[1]}).
	 * Returns {@code true} if at least the current slot was acquired.
	 */
	public boolean acquireLatestPair(LongPredicate isTimelineComplete, int[] outPair) {
		outPair[0] = -1;
		outPair[1] = -1;
		int current = acquireLatestCompletedSlot(isTimelineComplete);
		if (current < 0) {
			return false;
		}
		outPair[0] = current;
		Slot currentSlot = this.slots[current];
		long targetEpoch = currentSlot.continuityEpoch;
		long currentSeq = currentSlot.sequence;

		while (true) {
			Slot bestHist = null;
			long bestHistSeq = Long.MIN_VALUE;
			for (Slot slot : this.slots) {
				if (slot.index != current
						&& slot.state.get() == SlotState.READY
						&& slot.continuityEpoch == targetEpoch
						&& slot.sequence < currentSeq
						&& slot.sequence > bestHistSeq) {
					bestHistSeq = slot.sequence;
					bestHist = slot;
				}
			}
			if (bestHist == null) {
				break;
			}
			if (bestHist.state.compareAndSet(SlotState.READY, SlotState.READING)) {
				outPair[1] = bestHist.index;
				break;
			}
		}
		return true;
	}

	public void releaseReadSlot(int slotIndex) {
		if (slotIndex >= 0) {
			this.slots[slotIndex].state.compareAndSet(SlotState.READING, SlotState.READY);
		}
	}

	public void releaseReadPair(int currentSlot, int historySlot) {
		releaseReadSlot(historySlot);
		releaseReadSlot(currentSlot);
	}

	public void resetAll() {
		for (Slot slot : this.slots) {
			slot.state.set(SlotState.FREE);
			slot.clearMetadata();
		}
		this.nextSequence.set(0L);
		this.latestPublishedTimelineValue.set(0L);
	}
}
