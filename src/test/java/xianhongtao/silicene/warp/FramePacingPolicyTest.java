package xianhongtao.silicene.warp;

import org.junit.jupiter.api.Test;
import xianhongtao.silicene.config.SiliceneConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FramePacingPolicyTest {
	@Test
	void vsyncLocksToMonitorRefreshAndIgnoresManualLimit() {
		FramePacingPolicy.OutputTarget target = FramePacingPolicy.resolve(true, 120, 180.0f, true);
		assertTrue(target.asyncInterpolation());
		assertTrue(target.alignToVBlank());
		assertEquals(180.0, target.targetFps(), 1e-6);
	}

	@Test
	void manualOutputFpsTakesEffectWhenVsyncIsOff() {
		FramePacingPolicy.OutputTarget target = FramePacingPolicy.resolve(false, 240, 180.0f, true);
		assertTrue(target.asyncInterpolation());
		assertFalse(target.alignToVBlank());
		assertEquals(240.0, target.targetFps(), 1e-6);
	}

	@Test
	void autoAndUnlimitedOutputFpsResolveCorrectlyWhenVsyncIsOff() {
		FramePacingPolicy.OutputTarget auto =
				FramePacingPolicy.resolve(false, SiliceneConfig.AUTO_OUTPUT_FPS, 165.0f, true);
		assertTrue(auto.asyncInterpolation());
		assertFalse(auto.alignToVBlank());
		assertEquals(165.0, auto.targetFps(), 1e-6);

		FramePacingPolicy.OutputTarget unlimited =
				FramePacingPolicy.resolve(false, SiliceneConfig.UNLIMITED_OUTPUT_FPS, 165.0f, true);
		assertTrue(unlimited.asyncInterpolation());
		assertFalse(unlimited.alignToVBlank());
		assertEquals(0.0, unlimited.targetFps(), 1e-6);
	}

	@Test
	void clampOutputFpsRespectsBounds() {
		assertEquals(SiliceneConfig.AUTO_OUTPUT_FPS, SiliceneConfig.clampOutputFps(-10));
		assertEquals(145, SiliceneConfig.clampOutputFps(145));
		assertEquals(SiliceneConfig.UNLIMITED_OUTPUT_FPS, SiliceneConfig.clampOutputFps(999));
	}
}
