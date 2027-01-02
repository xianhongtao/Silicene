package xianhongtao.silicene.camera;

/**
 * Estimates camera angular velocity from high-frequency mouse deltas and computes a world-frame
 * pre-rotation offset scaled by measured end-to-end world-frame display age (CPU record + GPU
 * in-flight queue + render + display dwell) so the rendered frustum centers on where the player
 * will actually be looking while the frame is on screen.
 */
public final class CameraPreRotation {
	public static final float MAX_PRE_ROTATION_YAW_DEG = 35.0f;
	public static final float MAX_PRE_ROTATION_PITCH_DEG = 25.0f;
	public static final float MIN_FRAME_TIME_SEC = 0.001f;
	public static final float MAX_FRAME_TIME_SEC = 0.150f;
	public static final float MAX_FRAME_AGE_SEC = 0.250f;
	public static final long WINDOW_NANOS = 16_000_000L; // 16 ms steady velocity horizon
	public static final long FAST_WINDOW_NANOS = 6_000_000L; // 6 ms rapid flick / stop horizon
	public static final long STOP_SILENCE_START_NANOS = 2_000_000L; // begin tapering after 2 ms silence
	public static final long STOP_SILENCE_FULL_NANOS = 5_000_000L; // zero out after 5 ms silence
	public static final long IDLE_RESET_NANOS = 24_000_000L; // full stop reset after 24 ms without movement
	private static final float MIN_EFFECTIVE_SPAN_SEC = 0.004f;
	private static final long MEASURED_AGE_STALE_NANOS = 500_000_000L;

	private static final int RING_CAPACITY = 128;
	private static final float FRAME_TIME_EMA = 0.30f;
	private static final float FRAME_AGE_EMA = 0.15f;
	private static final float MAX_PITCH_DEG = 89.5f;

	private final long[] sampleTimes = new long[RING_CAPACITY];
	private final float[] sampleDYaw = new float[RING_CAPACITY];
	private final float[] sampleDPitch = new float[RING_CAPACITY];
	private int ringHead;
	private int ringCount;

	private boolean hasLastAngle;
	private float lastYawDeg;
	private float lastPitchDeg;
	private long lastSampleNanos;

	private float smoothedYawVelDegPerSec;
	private float smoothedPitchVelDegPerSec;
	private float smoothedWorldFrameSec = 1.0f / 60.0f;
	private float measuredFrameAgeSec;
	private long lastMeasuredAgeNanos;

	public record Offset(float yawDeltaDeg, float pitchDeltaDeg) {
		public static final Offset ZERO = new Offset(0.0f, 0.0f);
	}

	/**
	 * Direct delta recording for high-frequency SDL3 raw mouse samples (no angle wrapping ambiguity).
	 */
	public synchronized void recordDelta(float dYawDeg, float dPitchDeg, long timestampNanos) {
		if (dYawDeg == 0.0f && dPitchDeg == 0.0f) {
			return;
		}
		if (this.lastSampleNanos > 0L && (timestampNanos - this.lastSampleNanos) > IDLE_RESET_NANOS) {
			clearWindow();
		}
		appendSample(dYawDeg, dPitchDeg, timestampNanos);
		this.lastSampleNanos = timestampNanos;
	}

	/**
	 * Angle-based fallback recording when high-frequency mouse tracking is inactive.
	 */
	public synchronized void recordMouseSample(float yawDeg, float pitchDeg, long timestampNanos) {
		if (!this.hasLastAngle) {
			this.hasLastAngle = true;
			this.lastYawDeg = yawDeg;
			this.lastPitchDeg = pitchDeg;
			this.lastSampleNanos = timestampNanos;
			return;
		}
		long dtNanos = timestampNanos - this.lastSampleNanos;
		if (dtNanos > IDLE_RESET_NANOS || dtNanos <= 0L) {
			clearWindow();
			this.lastYawDeg = yawDeg;
			this.lastPitchDeg = pitchDeg;
			this.lastSampleNanos = timestampNanos;
			return;
		}
		float dYaw = wrapDegrees(yawDeg - this.lastYawDeg);
		float dPitch = pitchDeg - this.lastPitchDeg;
		this.lastYawDeg = yawDeg;
		this.lastPitchDeg = pitchDeg;
		if (dYaw != 0.0f || dPitch != 0.0f) {
			appendSample(dYaw, dPitch, timestampNanos);
			this.lastSampleNanos = timestampNanos;
		}
	}

	public synchronized void recordWorldFrameDurationNanos(long durationNanos) {
		if (durationNanos <= 0L) {
			return;
		}
		float sec = Math.max(MIN_FRAME_TIME_SEC, Math.min(MAX_FRAME_TIME_SEC, durationNanos * 1.0e-9f));
		this.smoothedWorldFrameSec = this.smoothedWorldFrameSec * (1.0f - FRAME_TIME_EMA) + sec * FRAME_TIME_EMA;
	}

	/**
	 * Records the actual end-to-end age of a world frame when presented by the async consumer.
	 * Averaging across all presents of each world slot naturally converges to the optimal midpoint
	 * lead time (including GPU queue depth, render duration, and on-screen dwell time).
	 */
	public synchronized void recordMeasuredFrameAgeNanos(long ageNanos, long nowNanos) {
		if (ageNanos <= 0L) {
			return;
		}
		float ageSec = ageNanos * 1.0e-9f;
		if (ageSec < MIN_FRAME_TIME_SEC || ageSec > MAX_FRAME_AGE_SEC) {
			return;
		}
		if (this.lastMeasuredAgeNanos == 0L || (nowNanos - this.lastMeasuredAgeNanos) > MEASURED_AGE_STALE_NANOS) {
			this.measuredFrameAgeSec = ageSec;
		} else {
			this.measuredFrameAgeSec = this.measuredFrameAgeSec * (1.0f - FRAME_AGE_EMA) + ageSec * FRAME_AGE_EMA;
		}
		this.lastMeasuredAgeNanos = nowNanos;
	}

	public synchronized float getEffectiveLeadTimeSec(long nowNanos) {
		if (this.lastMeasuredAgeNanos > 0L && (nowNanos - this.lastMeasuredAgeNanos) <= MEASURED_AGE_STALE_NANOS) {
			return this.measuredFrameAgeSec;
		}
		return this.smoothedWorldFrameSec;
	}

	public synchronized Offset computeOffset(long nowNanos, float strengthFactor) {
		if (strengthFactor <= 0.0f || this.ringCount == 0 || (nowNanos - this.lastSampleNanos) > IDLE_RESET_NANOS) {
			this.smoothedYawVelDegPerSec = 0.0f;
			this.smoothedPitchVelDegPerSec = 0.0f;
			return Offset.ZERO;
		}

		long cutoffLong = nowNanos - WINDOW_NANOS;
		long cutoffFast = nowNanos - FAST_WINDOW_NANOS;

		AxisWindow yawWin = collectAxisWindow(nowNanos, cutoffLong, cutoffFast, true);
		AxisWindow pitchWin = collectAxisWindow(nowNanos, cutoffLong, cutoffFast, false);

		if (yawWin.countLong == 0 && pitchWin.countLong == 0) {
			this.smoothedYawVelDegPerSec = 0.0f;
			this.smoothedPitchVelDegPerSec = 0.0f;
			return Offset.ZERO;
		}

		this.smoothedYawVelDegPerSec = updateAxisFromWindow(this.smoothedYawVelDegPerSec, yawWin, nowNanos);
		this.smoothedPitchVelDegPerSec = updateAxisFromWindow(this.smoothedPitchVelDegPerSec, pitchWin, nowNanos);

		float leadSec = getEffectiveLeadTimeSec(nowNanos);
		float scale = strengthFactor * leadSec;
		float yawDelta =
				clamp(this.smoothedYawVelDegPerSec * scale, -MAX_PRE_ROTATION_YAW_DEG, MAX_PRE_ROTATION_YAW_DEG);
		float pitchDelta =
				clamp(this.smoothedPitchVelDegPerSec * scale, -MAX_PRE_ROTATION_PITCH_DEG, MAX_PRE_ROTATION_PITCH_DEG);
		if (Math.abs(yawDelta) < 1.0e-3f && Math.abs(pitchDelta) < 1.0e-3f) {
			return Offset.ZERO;
		}
		return new Offset(yawDelta, pitchDelta);
	}

	private record AxisWindow(
			float sumLong,
			int countLong,
			float spanLongSec,
			float sumFast,
			int countFast,
			float spanFastSec,
			long newestTimeNanos,
			boolean reversedWithinWindow) {}

	private AxisWindow collectAxisWindow(long nowNanos, long cutoffLong, long cutoffFast, boolean isYaw) {
		float[] deltas = isYaw ? this.sampleDYaw : this.sampleDPitch;
		float sumLong = 0.0f;
		int countLong = 0;
		long oldestLongTime = nowNanos;
		long newestTimeNanos = 0L;
		boolean hadOlderBeforeCutoff = false;
		boolean reversedWithinWindow = false;
		float activeSign = 0.0f;

		float sumFast = 0.0f;
		int countFast = 0;
		long oldestFastTime = nowNanos;

		for (int i = 0; i < this.ringCount; i++) {
			int idx = (this.ringHead - 1 - i + RING_CAPACITY) % RING_CAPACITY;
			long ts = this.sampleTimes[idx];
			if (ts < cutoffLong) {
				hadOlderBeforeCutoff = true;
				break;
			}
			float delta = deltas[idx];
			if (delta == 0.0f) {
				continue;
			}
			float sign = Math.signum(delta);
			if (activeSign == 0.0f) {
				activeSign = sign;
				newestTimeNanos = ts;
			} else if (sign != activeSign) {
				// Stop accumulating past a direction reversal so old opposite-sign motion cannot cancel a fresh flick.
				reversedWithinWindow = true;
				break;
			}

			sumLong += delta;
			oldestLongTime = ts;
			countLong++;

			if (ts >= cutoffFast) {
				sumFast += delta;
				oldestFastTime = ts;
				countFast++;
			}
		}

		float longSpanSec = (!reversedWithinWindow && hadOlderBeforeCutoff)
				? (WINDOW_NANOS * 1.0e-9f)
				: clamp((nowNanos - oldestLongTime) * 1.0e-9f, MIN_EFFECTIVE_SPAN_SEC, WINDOW_NANOS * 1.0e-9f);
		boolean hadOlderFast = !reversedWithinWindow && (countLong > countFast || hadOlderBeforeCutoff);
		float fastSpanSec = hadOlderFast
				? (FAST_WINDOW_NANOS * 1.0e-9f)
				: clamp((nowNanos - oldestFastTime) * 1.0e-9f, MIN_EFFECTIVE_SPAN_SEC, FAST_WINDOW_NANOS * 1.0e-9f);

		return new AxisWindow(
				sumLong,
				countLong,
				longSpanSec,
				sumFast,
				countFast,
				fastSpanSec,
				newestTimeNanos,
				reversedWithinWindow);
	}

	private static float updateAxisFromWindow(float prevSmoothed, AxisWindow win, long nowNanos) {
		if (win.countLong == 0 || win.countFast == 0) {
			return 0.0f;
		}
		long tailSilenceNanos = Math.max(0L, nowNanos - win.newestTimeNanos);
		if (tailSilenceNanos >= STOP_SILENCE_FULL_NANOS) {
			// Mouse has been silent on this axis for >= 5 ms: snap immediately to zero to prevent stop overshoot.
			return 0.0f;
		}
		float silenceGain = 1.0f;
		if (tailSilenceNanos > STOP_SILENCE_START_NANOS) {
			silenceGain = (float) (STOP_SILENCE_FULL_NANOS - tailSilenceNanos)
					/ (float) (STOP_SILENCE_FULL_NANOS - STOP_SILENCE_START_NANOS);
		}

		float velLong = win.sumLong / win.spanLongSec;
		float velFast = win.sumFast / win.spanFastSec;

		// Direction reversal guard: snap immediately to the new direction so opposite-side black bars never form.
		if (win.reversedWithinWindow
				|| (prevSmoothed != 0.0f && velFast != 0.0f && Math.signum(velFast) != Math.signum(prevSmoothed))) {
			return velFast * silenceGain;
		}

		float absFast = Math.abs(velFast);
		float absLong = Math.abs(velLong);
		if (absFast < absLong && absLong > 1.0e-3f) {
			// Mouse is actively braking/decelerating: suppress prediction super-linearly by (velFast/velLong)
			// and snap downward immediately so prevSmoothed never drags pre-rotation past the stop point.
			float brakeRatio = absFast / absLong;
			float damped = velFast * brakeRatio * silenceGain;
			return (Math.abs(damped) < Math.abs(prevSmoothed)) ? damped : (prevSmoothed * 0.25f + damped * 0.75f);
		}

		// Steady pan or accelerating flick: weight the 6 ms horizon heavily so pre-rotation catches up quickly.
		float target = (0.65f * velFast + 0.35f * velLong) * silenceGain;
		float alpha = 0.85f;
		float blended = prevSmoothed * (1.0f - alpha) + target * alpha;
		return (silenceGain < 1.0f && Math.abs(target) < Math.abs(blended)) ? target : blended;
	}

	public synchronized void reset() {
		clearWindow();
		this.hasLastAngle = false;
		this.lastYawDeg = 0.0f;
		this.lastPitchDeg = 0.0f;
		this.lastSampleNanos = 0L;
		this.smoothedWorldFrameSec = 1.0f / 60.0f;
		this.measuredFrameAgeSec = 0.0f;
		this.lastMeasuredAgeNanos = 0L;
	}

	private void clearWindow() {
		this.ringHead = 0;
		this.ringCount = 0;
		this.smoothedYawVelDegPerSec = 0.0f;
		this.smoothedPitchVelDegPerSec = 0.0f;
	}

	private void appendSample(float dYaw, float dPitch, long timestampNanos) {
		this.sampleTimes[this.ringHead] = timestampNanos;
		this.sampleDYaw[this.ringHead] = dYaw;
		this.sampleDPitch[this.ringHead] = dPitch;
		this.ringHead = (this.ringHead + 1) % RING_CAPACITY;
		if (this.ringCount < RING_CAPACITY) {
			this.ringCount++;
		}
	}

	public static float clampPitch(float pitchDeg) {
		return clamp(pitchDeg, -MAX_PITCH_DEG, MAX_PITCH_DEG);
	}

	public static float wrapDegrees(float deg) {
		float wrapped = deg % 360.0f;
		if (wrapped >= 180.0f) {
			wrapped -= 360.0f;
		}
		if (wrapped < -180.0f) {
			wrapped += 360.0f;
		}
		return wrapped;
	}

	private static float clamp(float value, float min, float max) {
		return Math.max(min, Math.min(max, value));
	}
}
