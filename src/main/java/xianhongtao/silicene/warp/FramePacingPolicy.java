package xianhongtao.silicene.warp;

public final class FramePacingPolicy {
	public static final int UNLIMITED_FPS_THRESHOLD = 260;

	private FramePacingPolicy() {}

	public record OutputTarget(boolean asyncInterpolation, double targetFps, boolean alignToVBlank) {}

	public static OutputTarget resolve(
			boolean vsyncEnabled, int vanillaMaxFps, float monitorRefreshHz, boolean interpolationEnabled) {
		float refresh = (monitorRefreshHz >= 24.0f && monitorRefreshHz <= 1000.0f) ? monitorRefreshHz : 60.0f;
		if (!interpolationEnabled) {
			return new OutputTarget(false, 0.0, vsyncEnabled);
		}
		if (vsyncEnabled) {
			return new OutputTarget(true, refresh, true);
		}
		if (vanillaMaxFps > 0 && vanillaMaxFps < UNLIMITED_FPS_THRESHOLD) {
			return new OutputTarget(true, vanillaMaxFps, false);
		}
		if (Boolean.getBoolean("silicene.uncappedAsync")) {
			return new OutputTarget(true, 0.0, false);
		}
		// VSync OFF + Unlimited: cap reprojection output to monitor refresh rate to avoid starving world rendering.
		return new OutputTarget(true, refresh, false);
	}

	public static long frameIntervalNanos(double targetFps) {
		if (targetFps <= 0.0) {
			return 0L;
		}
		return Math.round(1_000_000_000.0 / targetFps);
	}
}
