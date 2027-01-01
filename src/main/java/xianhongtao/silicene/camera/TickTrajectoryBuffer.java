package xianhongtao.silicene.camera;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free, pure-Java adaptive tick trajectory buffer for 6DoF translation continuity.
 * <p>
 * The MC main thread records post-collision camera coordinates at the end of each 20Hz tick
 * into an immutable ring snapshot (up to {@value #CAPACITY} keyframes). The async consumer thread
 * advances a private bounded-rate ({@code 0.75x..1.25x}) playhead strictly clamped within completed
 * keyframes {@code [minU, maxU]}, eliminating 20Hz boundary stalls without ever extrapolating past walls.
 */
public final class TickTrajectoryBuffer {
	public static final int CAPACITY = 8;
	public static final long NOMINAL_TICK_NANOS = 50_000_000L; // 20 TPS
	public static final long BASE_SAFETY_PAD_NANOS = 1_000_000L; // 1 ms base pad
	public static final long MAX_JITTER_DELAY_NANOS = 3L * NOMINAL_TICK_NANOS; // 3 nominal ticks (150 ms)
	public static final long MAX_EFFECTIVE_TICK_NANOS = 5L * NOMINAL_TICK_NANOS; // down to 4 TPS
	public static final double MIN_PLAYBACK_RATE = 0.75;
	public static final double MAX_PLAYBACK_RATE = 1.25;

	private static final int JITTER_WINDOW = 32;
	private static final int TPS_SPAN_TICKS = 12;
	private static final double JITTER_DECAY_PER_TICK = 0.90;
	private static final double ENVELOPE_RELAX_ALPHA = 0.12;

	public record Keyframe(
			double x, double y, double z, float fovYDeg, CameraEffects effects, long tickSeq, long timestampNanos) {}

	public record Sample(
			double x, double y, double z, float fovYDeg, CameraEffects effects, double playheadU, boolean valid) {
		public static final Sample INVALID = new Sample(0.0, 0.0, 0.0, 0.0f, CameraEffects.NONE, 0.0, false);
	}

	private record Snapshot(Keyframe[] frames, long epoch, long effectiveTickNanos, long jitterDelayNanos) {}

	private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();

	// Producer-thread-only state (MC main thread)
	private final Keyframe[] producerRing = new Keyframe[CAPACITY];
	private int producerCount;
	private long producerTickSeq;
	private long producerEpoch = -1L;

	private final long[] arrivalTimestamps = new long[TPS_SPAN_TICKS + 1];
	private int arrivalCount;

	private final long[] jitterWindow = new long[JITTER_WINDOW];
	private int jitterHead;
	private int jitterCount;
	private long envelopeBaselineNanos;
	private long smoothedJitterNanos;
	private long effectiveTickNanos = NOMINAL_TICK_NANOS;

	// Consumer-thread-only playhead state (async reprojection thread)
	private long consumerEpoch = -1L;
	private double playheadU;
	private long lastSampleNanos;
	private boolean playheadInitialized;

	/**
	 * Records a post-collision camera coordinate at the completion of a game tick.
	 */
	public synchronized void recordTick(double x, double y, double z, long timestampNanos, long epoch) {
		recordTick(x, y, z, 0.0f, CameraEffects.NONE, timestampNanos, epoch);
	}

	/**
	 * Records a post-collision camera coordinate and end-of-tick vertical FOV at the completion of a game tick.
	 */
	public synchronized void recordTick(double x, double y, double z, float fovYDeg, long timestampNanos, long epoch) {
		recordTick(x, y, z, fovYDeg, CameraEffects.NONE, timestampNanos, epoch);
	}

	/**
	 * Records a post-collision camera coordinate, end-of-tick vertical FOV, and view-space effects.
	 */
	public synchronized void recordTick(
			double x, double y, double z, float fovYDeg, CameraEffects effects, long timestampNanos, long epoch) {
		if (epoch != this.producerEpoch) {
			resetProducerLocked(epoch);
		}
		long seq = ++this.producerTickSeq;

		if (this.producerCount > 0) {
			Keyframe prev = this.producerRing[this.producerCount - 1];
			long dt = timestampNanos - prev.timestampNanos();
			if (dt > 0L && dt < 2_000_000_000L) {
				long expected = this.envelopeBaselineNanos + NOMINAL_TICK_NANOS;
				long lateness = timestampNanos - expected;
				long sampleJitter;
				if (lateness <= 0L) {
					// Pull lower envelope down immediately on early arrival.
					this.envelopeBaselineNanos = timestampNanos;
					sampleJitter = 0L;
				} else {
					sampleJitter = Math.min(MAX_JITTER_DELAY_NANOS, lateness);
					// Gently relax lower envelope toward late arrivals (and cap lag at MAX_JITTER_DELAY_NANOS)
					// so a one-off stall re-baselines cleanly once steady ticks resume.
					long relaxed = expected + (long) (lateness * ENVELOPE_RELAX_ALPHA);
					this.envelopeBaselineNanos = Math.max(relaxed, timestampNanos - MAX_JITTER_DELAY_NANOS);
				}

				this.jitterWindow[this.jitterHead] = sampleJitter;
				this.jitterHead = (this.jitterHead + 1) % JITTER_WINDOW;
				if (this.jitterCount < JITTER_WINDOW) {
					this.jitterCount++;
				}

				long tailJitter = computeUpperTailJitterLocked();
				if (tailJitter >= this.smoothedJitterNanos) {
					// Instantaneous rise when jitter increases.
					this.smoothedJitterNanos = Math.min(MAX_JITTER_DELAY_NANOS, tailJitter);
				} else {
					// Gradual decay back down when arrivals stabilize.
					long decayed = (long) (this.smoothedJitterNanos * JITTER_DECAY_PER_TICK);
					this.smoothedJitterNanos = Math.max(tailJitter, decayed);
				}
			} else {
				this.envelopeBaselineNanos = timestampNanos;
			}
		} else {
			this.envelopeBaselineNanos = timestampNanos;
			this.smoothedJitterNanos = 0L;
		}

		// Record keyframe into immutable ring buffer.
		Keyframe kf =
				new Keyframe(x, y, z, fovYDeg, effects != null ? effects : CameraEffects.NONE, seq, timestampNanos);
		if (this.producerCount < CAPACITY) {
			this.producerRing[this.producerCount++] = kf;
		} else {
			System.arraycopy(this.producerRing, 1, this.producerRing, 0, CAPACITY - 1);
			this.producerRing[CAPACITY - 1] = kf;
		}

		// Record arrival timestamp for below-20-TPS effective period estimation.
		if (this.arrivalCount < this.arrivalTimestamps.length) {
			this.arrivalTimestamps[this.arrivalCount++] = timestampNanos;
		} else {
			System.arraycopy(this.arrivalTimestamps, 1, this.arrivalTimestamps, 0, this.arrivalTimestamps.length - 1);
			this.arrivalTimestamps[this.arrivalTimestamps.length - 1] = timestampNanos;
		}
		if (this.arrivalCount >= 2) {
			long spanTicks = this.arrivalCount - 1L;
			long elapsed = this.arrivalTimestamps[this.arrivalCount - 1] - this.arrivalTimestamps[0];
			if (elapsed > 0L) {
				long avgPeriod = elapsed / spanTicks;
				this.effectiveTickNanos = Math.max(NOMINAL_TICK_NANOS, Math.min(MAX_EFFECTIVE_TICK_NANOS, avgPeriod));
			}
		}

		Keyframe[] copy = new Keyframe[this.producerCount];
		System.arraycopy(this.producerRing, 0, copy, 0, this.producerCount);
		long delayNanos = Math.min(MAX_JITTER_DELAY_NANOS, BASE_SAFETY_PAD_NANOS + this.smoothedJitterNanos);
		this.snapshot.set(new Snapshot(copy, epoch, this.effectiveTickNanos, delayNanos));
	}

	private long computeUpperTailJitterLocked() {
		if (this.jitterCount == 0) {
			return 0L;
		}
		long[] sorted = Arrays.copyOf(this.jitterWindow, this.jitterCount);
		Arrays.sort(sorted);
		int p90Idx = Math.min(this.jitterCount - 1, (int) Math.floor((this.jitterCount - 1) * 0.90));
		return sorted[p90Idx];
	}

	public synchronized void reset(long newEpoch) {
		resetProducerLocked(newEpoch);
		this.snapshot.set(null);
	}

	private void resetProducerLocked(long epoch) {
		this.producerEpoch = epoch;
		this.producerCount = 0;
		this.producerTickSeq = 0L;
		this.arrivalCount = 0;
		this.jitterHead = 0;
		this.jitterCount = 0;
		this.envelopeBaselineNanos = 0L;
		this.smoothedJitterNanos = 0L;
		this.effectiveTickNanos = NOMINAL_TICK_NANOS;
	}

	public long getCurrentJitterDelayNanos() {
		Snapshot snap = this.snapshot.get();
		return snap != null ? snap.jitterDelayNanos() : 0L;
	}

	public long getEffectiveTickNanos() {
		Snapshot snap = this.snapshot.get();
		return snap != null ? snap.effectiveTickNanos() : NOMINAL_TICK_NANOS;
	}

	/**
	 * Samples a collision-safe interpolated position at {@code nowNanos} on the async consumer thread.
	 * Uses a bounded-rate playhead ({@code 0.75x..1.25x}) strictly clamped inside completed keyframes
	 * {@code [minU, maxU]} so it never extrapolates across tick boundaries.
	 */
	public Sample sampleForAsyncConsumer(long nowNanos, long expectedEpoch) {
		Snapshot snap = this.snapshot.get();
		if (snap == null || snap.epoch() != expectedEpoch || snap.frames().length < 2) {
			return Sample.INVALID;
		}

		Keyframe[] frames = snap.frames();
		Keyframe first = frames[0];
		Keyframe latest = frames[frames.length - 1];
		double minU = first.tickSeq();
		double maxU = latest.tickSeq();

		double elapsedTicks = (double) (nowNanos - latest.timestampNanos()) / (double) snap.effectiveTickNanos();
		double delayTicks = (double) snap.jitterDelayNanos() / (double) snap.effectiveTickNanos();
		double targetU = clamp(maxU - 1.0 + elapsedTicks - delayTicks, minU, maxU);

		if (!this.playheadInitialized || this.consumerEpoch != snap.epoch()) {
			this.consumerEpoch = snap.epoch();
			this.playheadU = targetU;
			this.lastSampleNanos = nowNanos;
			this.playheadInitialized = true;
		} else {
			long dtNanos = nowNanos - this.lastSampleNanos;
			this.lastSampleNanos = nowNanos;
			if (dtNanos > 0L && dtNanos < 500_000_000L) {
				double dtTicks = (double) dtNanos / (double) snap.effectiveTickNanos();
				double error = targetU - this.playheadU;
				double rate = clamp(1.0 + error * 0.5, MIN_PLAYBACK_RATE, MAX_PLAYBACK_RATE);
				this.playheadU = clamp(this.playheadU + dtTicks * rate, minU, maxU);
			} else if (dtNanos >= 500_000_000L) {
				this.playheadU = targetU;
			}
		}

		double u = clamp(this.playheadU, minU, maxU);
		for (int i = 0; i < frames.length - 1; i++) {
			Keyframe k0 = frames[i];
			Keyframe k1 = frames[i + 1];
			if (u >= k0.tickSeq() && u <= k1.tickSeq()) {
				double span = k1.tickSeq() - k0.tickSeq();
				double alpha = span > 0.0 ? clamp((u - k0.tickSeq()) / span, 0.0, 1.0) : 0.0;
				double x = k0.x() + (k1.x() - k0.x()) * alpha;
				double y = k0.y() + (k1.y() - k0.y()) * alpha;
				double z = k0.z() + (k1.z() - k0.z()) * alpha;
				float fovY = (k0.fovYDeg() > 0.0f && k1.fovYDeg() > 0.0f)
						? (float) (k0.fovYDeg() + (k1.fovYDeg() - k0.fovYDeg()) * alpha)
						: k1.fovYDeg();
				CameraEffects fx = CameraEffects.lerp(k0.effects(), k1.effects(), (float) alpha);
				return new Sample(x, y, z, fovY, fx, u, true);
			}
		}
		return new Sample(latest.x(), latest.y(), latest.z(), latest.fovYDeg(), latest.effects(), maxU, true);
	}

	private static double clamp(double v, double min, double max) {
		return Math.max(min, Math.min(max, v));
	}
}
