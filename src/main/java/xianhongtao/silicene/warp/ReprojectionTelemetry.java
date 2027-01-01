package xianhongtao.silicene.warp;

import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.camera.CameraPreRotation;
import xianhongtao.silicene.vulkan.VulkanPriorityHelper;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

/**
 * Rolling 5-second performance telemetry for the async reprojection loop (frame pacing p99/max,
 * world-frame age, mid-frame submission split count, Vulkan/D3D12 wait breakdown, and warp angles).
 * Logs at DEBUG by default; pass {@code -Dsilicene.logStats=true} to emit at INFO.
 */
public final class ReprojectionTelemetry {
	private static final long STATS_INTERVAL_NANOS = 5_000_000_000L;
	private static final int FRAME_TIME_RING_SIZE = 2048;
	private static final boolean LOG_STATS_INFO = Boolean.getBoolean("silicene.logStats");

	private final AtomicInteger worldFramesSubmitted = new AtomicInteger();
	private final AtomicInteger midFrameSplitsTotal = new AtomicInteger();
	private final long[] frameIntervalsNanos = new long[FRAME_TIME_RING_SIZE];

	private int frameIntervalCount;
	private long lastPresentEndNanos;
	private long windowStartNanos;
	private int asyncFrames;
	private int noSlotHits;
	private long waitVkNanos;
	private long waitD3dNanos;
	private long acquireWaitNanos;
	private long submitNanos;
	private long presentNanos;
	private double warpSumDeg;
	private double warpMaxDeg;
	private double transSumBlocks;
	private double transMaxBlocks;
	private int sixDofFrames;
	private long frameAgeSumNanos;
	private int frameAgeCount;

	private volatile double predMaxDeg;
	private volatile int lastWorldW;
	private volatile int lastWorldH;
	private volatile int lastOutW;
	private volatile int lastOutH;
	private volatile LongConsumer frameAgeListener;

	public void setFrameAgeListener(LongConsumer frameAgeListener) {
		this.frameAgeListener = frameAgeListener;
	}

	public void recordWorldFrameSubmitted() {
		this.worldFramesSubmitted.incrementAndGet();
	}

	public void recordMidFrameSplits(int splitCount) {
		if (splitCount > 0) {
			this.midFrameSplitsTotal.addAndGet(splitCount);
		}
	}

	public void recordPreRotationSample(float yawDeltaDeg, float pitchDeltaDeg) {
		double mag = Math.hypot(yawDeltaDeg, pitchDeltaDeg);
		if (mag > this.predMaxDeg) {
			this.predMaxDeg = mag;
		}
	}

	public void recordNoSlotHit() {
		this.noSlotHits++;
	}

	public void recordTimings(long waitVkNs, long waitD3dNs, long acquireWaitNs, long submitNs, long presentNs) {
		this.waitVkNanos += waitVkNs;
		this.waitD3dNanos += waitD3dNs;
		this.acquireWaitNanos += acquireWaitNs;
		this.submitNanos += submitNs;
		this.presentNanos += presentNs;
	}

	public void recordPresentedFrame(
			CameraPose renderPose,
			CameraPose presentPose,
			FrameMailbox.Slot slot,
			long presentEndNanos,
			boolean guiOpen,
			boolean used6Dof) {
		this.asyncFrames++;
		if (used6Dof) {
			this.sixDofFrames++;
		}
		if (this.lastPresentEndNanos > 0L) {
			long dt = presentEndNanos - this.lastPresentEndNanos;
			if (dt > 0L && this.frameIntervalCount < FRAME_TIME_RING_SIZE) {
				this.frameIntervalsNanos[this.frameIntervalCount++] = dt;
			}
		}
		this.lastPresentEndNanos = presentEndNanos;

		if (renderPose != null && presentPose != null) {
			float dYaw = CameraPreRotation.wrapDegrees(presentPose.yawDeg() - renderPose.yawDeg());
			float dPitch = presentPose.pitchDeg() - renderPose.pitchDeg();
			double warpDeg = Math.hypot(dYaw, dPitch);
			this.warpSumDeg += warpDeg;
			if (warpDeg > this.warpMaxDeg) {
				this.warpMaxDeg = warpDeg;
			}
			double dx = renderPose.posX() - presentPose.posX();
			double dy = renderPose.posY() - presentPose.posY();
			double dz = renderPose.posZ() - presentPose.posZ();
			double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
			this.transSumBlocks += dist;
			if (dist > this.transMaxBlocks) {
				this.transMaxBlocks = dist;
			}
		}
		if (!guiOpen && renderPose != null && renderPose.timestampNanos() > 0L) {
			long ageNanos = presentEndNanos - renderPose.timestampNanos();
			if (ageNanos >= 1_000_000L && ageNanos <= 250_000_000L) {
				this.frameAgeSumNanos += ageNanos;
				this.frameAgeCount++;
				LongConsumer listener = this.frameAgeListener;
				if (listener != null) {
					listener.accept(ageNanos);
				}
			}
		}
		if (slot != null) {
			this.lastWorldW = slot.worldWidth;
			this.lastWorldH = slot.worldHeight;
			this.lastOutW = slot.width;
			this.lastOutH = slot.height;
		}
	}

	public void resetGap() {
		this.lastPresentEndNanos = 0L;
	}

	public void resetWindow() {
		this.windowStartNanos = System.nanoTime();
		this.asyncFrames = 0;
		this.noSlotHits = 0;
		this.frameIntervalCount = 0;
		this.lastPresentEndNanos = 0L;
		this.waitVkNanos = 0L;
		this.waitD3dNanos = 0L;
		this.acquireWaitNanos = 0L;
		this.submitNanos = 0L;
		this.presentNanos = 0L;
		this.warpSumDeg = 0.0;
		this.warpMaxDeg = 0.0;
		this.transSumBlocks = 0.0;
		this.transMaxBlocks = 0.0;
		this.sixDofFrames = 0;
		this.frameAgeSumNanos = 0L;
		this.frameAgeCount = 0;
		this.predMaxDeg = 0.0;
		this.worldFramesSubmitted.set(0);
		this.midFrameSplitsTotal.set(0);
	}

	public void maybeLog(FramePacingPolicy.OutputTarget target, boolean isDxgi, boolean usingDedicatedComputeQueue) {
		long now = System.nanoTime();
		long elapsed = now - this.windowStartNanos;
		if (elapsed < STATS_INTERVAL_NANOS) {
			return;
		}

		double seconds = elapsed * 1.0e-9;
		int frames = this.asyncFrames;
		double asyncFps = frames / seconds;
		int worldFrames = this.worldFramesSubmitted.getAndSet(0);
		int midSplits = this.midFrameSplitsTotal.getAndSet(0);
		double worldFps = worldFrames / seconds;
		double avgSplitsPerWorld = worldFrames > 0 ? (double) midSplits / worldFrames : 0.0;
		double denom = Math.max(1, frames);

		double avgWaitVkMs = (this.waitVkNanos / denom) * 1.0e-6;
		double avgWaitD3dMs = (this.waitD3dNanos / denom) * 1.0e-6;
		double avgAcquireWaitMs = (this.acquireWaitNanos / denom) * 1.0e-6;
		double avgSubmitMs = (this.submitNanos / denom) * 1.0e-6;
		double avgPresentMs = (this.presentNanos / denom) * 1.0e-6;
		double avgWarpDeg = this.warpSumDeg / denom;
		double maxWarpDeg = this.warpMaxDeg;
		double avgTransBlocks = this.transSumBlocks / denom;
		double maxTransBlocks = this.transMaxBlocks;
		double sixDofPct = (this.sixDofFrames * 100.0) / denom;
		double avgAgeMs = this.frameAgeCount > 0 ? ((double) this.frameAgeSumNanos / this.frameAgeCount) * 1.0e-6 : 0.0;
		double maxPredDeg = this.predMaxDeg;

		double p99FrameMs = 0.0;
		double maxFrameMs = 0.0;
		int intervalCount = this.frameIntervalCount;
		if (intervalCount > 0) {
			long[] sorted = Arrays.copyOf(this.frameIntervalsNanos, intervalCount);
			Arrays.sort(sorted);
			int p99Idx = Math.min(intervalCount - 1, (int) Math.floor(intervalCount * 0.99));
			p99FrameMs = sorted[p99Idx] * 1.0e-6;
			maxFrameMs = sorted[intervalCount - 1] * 1.0e-6;
		}

		if (LOG_STATS_INFO || Silicene.LOGGER.isDebugEnabled()) {
			String presentQueueLabel = isDxgi
					? "dxgi(" + VulkanPriorityHelper.grantedD3D12PriorityDesc() + ")"
					: ((usingDedicatedComputeQueue && VulkanPriorityHelper.canComputeQueuePresent())
							? "compute"
							: "graphics");
			String msg =
					"Silicene stats (5s): asyncFps={}, p99={}ms, max={}ms, worldFps={}, age={}ms, splits={}/f, noSlot={}, waitVk={}ms, waitD3d={}ms, acquireWait={}ms, submit={}ms, present={}ms, warpAvg={}deg, warpMax={}deg, transAvg={}b, transMax={}b, 6dof={}%, predMax={}deg, res={}x{}->{}x{}, targetFps={}, vblank={}, presentQ={}, prio={}";
			Object[] args = new Object[] {
				String.format("%.1f", asyncFps),
				String.format("%.2f", p99FrameMs),
				String.format("%.2f", maxFrameMs),
				String.format("%.1f", worldFps),
				String.format("%.1f", avgAgeMs),
				String.format("%.1f", avgSplitsPerWorld),
				this.noSlotHits,
				String.format("%.2f", avgWaitVkMs),
				String.format("%.2f", avgWaitD3dMs),
				String.format("%.2f", avgAcquireWaitMs),
				String.format("%.2f", avgSubmitMs),
				String.format("%.2f", avgPresentMs),
				String.format("%.2f", avgWarpDeg),
				String.format("%.2f", maxWarpDeg),
				String.format("%.3f", avgTransBlocks),
				String.format("%.3f", maxTransBlocks),
				String.format("%.0f", sixDofPct),
				String.format("%.2f", maxPredDeg),
				this.lastWorldW,
				this.lastWorldH,
				this.lastOutW,
				this.lastOutH,
				String.format("%.1f", target.targetFps()),
				target.alignToVBlank(),
				presentQueueLabel,
				VulkanPriorityHelper.grantedComputePriorityDesc()
			};
			if (LOG_STATS_INFO) {
				Silicene.LOGGER.info(msg, args);
			} else {
				Silicene.LOGGER.debug(msg, args);
			}
		}

		this.windowStartNanos = now;
		this.asyncFrames = 0;
		this.noSlotHits = 0;
		this.frameIntervalCount = 0;
		this.waitVkNanos = 0L;
		this.waitD3dNanos = 0L;
		this.acquireWaitNanos = 0L;
		this.submitNanos = 0L;
		this.presentNanos = 0L;
		this.warpSumDeg = 0.0;
		this.warpMaxDeg = 0.0;
		this.transSumBlocks = 0.0;
		this.transMaxBlocks = 0.0;
		this.sixDofFrames = 0;
		this.frameAgeSumNanos = 0L;
		this.frameAgeCount = 0;
		this.predMaxDeg = 0.0;
	}
}
