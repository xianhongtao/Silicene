package xianhongtao.silicene.warp;

import xianhongtao.silicene.config.SiliceneConfig;

public final class FramePacingPolicy {
	private FramePacingPolicy() {}

	public record OutputTarget(boolean asyncInterpolation, double targetFps, boolean alignToVBlank) {}

	public static OutputTarget resolve(
			boolean vsyncEnabled, int outputFpsLimit, float monitorRefreshHz, boolean interpolationEnabled) {
		float refresh = (monitorRefreshHz >= 24.0f && monitorRefreshHz <= 1000.0f) ? monitorRefreshHz : 60.0f;
		if (!interpolationEnabled) {
			return new OutputTarget(false, 0.0, vsyncEnabled);
		}
		if (vsyncEnabled) {
			return new OutputTarget(true, refresh, true);
		}
		if (outputFpsLimit >= SiliceneConfig.UNLIMITED_OUTPUT_FPS || Boolean.getBoolean("silicene.uncappedAsync")) {
			return new OutputTarget(true, 0.0, false);
		}
		if (outputFpsLimit > SiliceneConfig.AUTO_OUTPUT_FPS) {
			return new OutputTarget(true, outputFpsLimit, false);
		}
		// VSync OFF + Auto: cap reprojection output to monitor refresh rate to avoid starving world rendering.
		return new OutputTarget(true, refresh, false);
	}

	public static long frameIntervalNanos(double targetFps) {
		if (targetFps <= 0.0) {
			return 0L;
		}
		return Math.round(1_000_000_000.0 / targetFps);
	}
}
