package xianhongtao.silicene.camera;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickTrajectoryBufferTest {
	private static final long TICK_NS = TickTrajectoryBuffer.NOMINAL_TICK_NANOS;

	@Test
	void interpolatesSmoothlyAt20HzAndNeverExtrapolatesPastLastKeyframe() {
		TickTrajectoryBuffer buf = new TickTrajectoryBuffer();
		long t0 = 1_000_000_000L;

		buf.recordTick(0.0, 64.0, 0.0, t0, 1L);
		assertFalse(buf.sampleForAsyncConsumer(t0 + 10_000_000L, 1L).valid());

		buf.recordTick(1.0, 64.0, 0.0, t0 + TICK_NS, 1L);
		buf.recordTick(2.0, 64.0, 0.0, t0 + 2L * TICK_NS, 1L);
		buf.recordTick(3.0, 64.0, 0.0, t0 + 3L * TICK_NS, 1L);

		// Sample at 200Hz (every 5ms) across a full 50ms tick interval: positions must advance monotonically within [0,
		// 3].
		double prevX = -1.0;
		for (int i = 0; i <= 10; i++) {
			long now = t0 + 3L * TICK_NS + i * 5_000_000L;
			TickTrajectoryBuffer.Sample s = buf.sampleForAsyncConsumer(now, 1L);
			assertTrue(s.valid());
			assertTrue(s.x() >= 0.0 && s.x() <= 3.0, "Out-of-bounds x: " + s.x());
			assertTrue(s.x() >= prevX - 1e-9, "Playhead moved backward: " + prevX + " -> " + s.x());
			prevX = s.x();
		}

		// Simulate a 500ms main-thread stall: must clamp strictly at last completed keyframe (3.0), never
		// extrapolating.
		TickTrajectoryBuffer.Sample stalled = buf.sampleForAsyncConsumer(t0 + 3L * TICK_NS + 500_000_000L, 1L);
		assertTrue(stalled.valid());
		assertEquals(3.0, stalled.x(), 1e-6);
		assertEquals(64.0, stalled.y(), 1e-6);
	}

	@Test
	void jitterBufferRisesImmediatelyOnSpikesRespectsCapAndDecaysWhenSteady() {
		TickTrajectoryBuffer buf = new TickTrajectoryBuffer();
		long t = 1_000_000_000L;

		for (int i = 0; i < 6; i++) {
			buf.recordTick(i, 64.0, 0.0, t, 1L);
			t += TICK_NS;
		}
		long steadyDelay = buf.getCurrentJitterDelayNanos();
		assertEquals(TickTrajectoryBuffer.BASE_SAFETY_PAD_NANOS, steadyDelay);

		// Inject jittery late arrivals (+30ms late spikes).
		for (int i = 6; i < 12; i++) {
			long lateOffset = (i % 2 == 0) ? 30_000_000L : 0L;
			buf.recordTick(i, 64.0, 0.0, t + lateOffset, 1L);
			t += TICK_NS;
		}
		long elevatedDelay = buf.getCurrentJitterDelayNanos();
		assertTrue(elevatedDelay >= 25_000_000L, "Expected immediate jitter rise, got " + elevatedDelay);
		assertTrue(elevatedDelay <= TickTrajectoryBuffer.MAX_JITTER_DELAY_NANOS);

		// Inject a massive 400ms hitch: jitter delay must remain capped at 3 nominal ticks (150ms).
		t += 400_000_000L;
		buf.recordTick(12, 64.0, 0.0, t, 1L);
		assertTrue(buf.getCurrentJitterDelayNanos() <= TickTrajectoryBuffer.MAX_JITTER_DELAY_NANOS);

		// Feed steady 50ms ticks until the 32-tick window clears and exponential decay brings delay back down.
		for (int i = 13; i < 70; i++) {
			t += TICK_NS;
			buf.recordTick(i, 64.0, 0.0, t, 1L);
		}
		assertTrue(
				buf.getCurrentJitterDelayNanos() < 15_000_000L,
				"Expected jitter delay to decay when steady, got " + buf.getCurrentJitterDelayNanos());
	}

	@Test
	void adaptsEffectivePeriodWhenTpsDropsBelow20() {
		TickTrajectoryBuffer buf = new TickTrajectoryBuffer();
		long t = 1_000_000_000L;
		long slowTickNs = 100_000_000L; // 10 TPS (2x nominal period)

		for (int i = 0; i < 10; i++) {
			buf.recordTick(i * 1.0, 64.0, 0.0, t, 1L);
			t += slowTickNs;
		}

		long effPeriod = buf.getEffectiveTickNanos();
		assertTrue(
				effPeriod >= 95_000_000L && effPeriod <= 105_000_000L,
				"Expected ~100ms effective period at 10 TPS, got " + effPeriod);

		// Over 50ms of wall-clock time at 10 TPS, playhead should advance by ~0.5 ticks (not 1.0 tick).
		long lastTickTime = t - slowTickNs;
		TickTrajectoryBuffer.Sample s0 = buf.sampleForAsyncConsumer(lastTickTime, 1L);
		TickTrajectoryBuffer.Sample sHalf = buf.sampleForAsyncConsumer(lastTickTime + 50_000_000L, 1L);
		assertTrue(s0.valid() && sHalf.valid());
		double deltaU = sHalf.playheadU() - s0.playheadU();
		assertTrue(deltaU > 0.30 && deltaU < 0.70, "Expected ~0.5 tick advance over 50ms at 10 TPS, got " + deltaU);
	}

	@Test
	void invalidatesImmediatelyOnEpochChangeAndReanchorsInPoseSampler() {
		PoseSampler sampler = new PoseSampler();
		sampler.updateLatestPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f);
		long t0 = 1_000_000_000L;

		sampler.recordTickPosition(10.0, 64.0, 0.0, t0);
		sampler.recordTickPosition(12.0, 64.0, 0.0, t0 + TICK_NS);
		CameraPose smoothed = sampler.samplePresentPose(t0 + TICK_NS + 25_000_000L);
		assertTrue(smoothed.posX() >= 10.0 && smoothed.posX() <= 12.0);

		// Teleport / dimension change increments continuityEpoch: old trajectory must be invalidated immediately.
		sampler.incrementContinuityEpoch();
		sampler.updateLatestPosition(500.0, 70.0, -300.0);
		CameraPose postTeleport = sampler.samplePresentPose(t0 + 2L * TICK_NS);
		assertEquals(500.0, postTeleport.posX(), 1e-6);
		assertEquals(70.0, postTeleport.posY(), 1e-6);
		assertEquals(-300.0, postTeleport.posZ(), 1e-6);

		// After 2 new ticks in the new epoch, trajectory interpolation resumes cleanly around the new anchor.
		sampler.recordTickPosition(500.0, 70.0, -300.0, t0 + 2L * TICK_NS);
		sampler.recordTickPosition(502.0, 70.0, -300.0, t0 + 3L * TICK_NS);
		CameraPose resumed = sampler.samplePresentPose(t0 + 3L * TICK_NS + 20_000_000L);
		assertTrue(resumed.posX() >= 500.0 && resumed.posX() <= 502.0);
	}
}
