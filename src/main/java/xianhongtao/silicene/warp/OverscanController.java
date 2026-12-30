package xianhongtao.silicene.warp;

/**
 * Computes symmetric horizontal/vertical overscan dimensions and perspective FOV expansion
 * with exact integer-pixel center crop alignment.
 */
public final class OverscanController {
	public static final int MIN_PERCENT = 0;
	public static final int MAX_PERCENT = 40;
	public static final float MAX_EXPANDED_FOV_DEG = 174.0f;

	private OverscanController() {}

	public record Layout(
			int outputWidth,
			int outputHeight,
			int worldWidth,
			int worldHeight,
			int cropOffsetX,
			int cropOffsetY,
			float scaleX,
			float scaleY,
			boolean active) {
		public static Layout identity(int width, int height) {
			int w = Math.max(0, width);
			int h = Math.max(0, height);
			return new Layout(w, h, w, h, 0, 0, 1.0f, 1.0f, false);
		}
	}

	public static Layout compute(
			int outputWidth, int outputHeight, int horizontalPercent, int verticalPercent, int maxImageDimension2D) {
		if (outputWidth <= 0 || outputHeight <= 0) {
			return Layout.identity(outputWidth, outputHeight);
		}
		int hPct = Math.max(MIN_PERCENT, Math.min(MAX_PERCENT, horizontalPercent));
		int vPct = Math.max(MIN_PERCENT, Math.min(MAX_PERCENT, verticalPercent));
		if (hPct == 0 && vPct == 0) {
			return Layout.identity(outputWidth, outputHeight);
		}

		int maxDim = maxImageDimension2D > 0 ? maxImageDimension2D : 16384;
		int maxPadX = Math.max(0, (maxDim - outputWidth) / 2);
		int maxPadY = Math.max(0, (maxDim - outputHeight) / 2);

		int padX = Math.min(maxPadX, Math.round((outputWidth * (float) hPct) / 200.0f));
		int padY = Math.min(maxPadY, Math.round((outputHeight * (float) vPct) / 200.0f));

		int worldWidth = outputWidth + 2 * padX;
		int worldHeight = outputHeight + 2 * padY;
		float scaleX = (float) worldWidth / (float) outputWidth;
		float scaleY = (float) worldHeight / (float) outputHeight;
		boolean active = padX > 0 || padY > 0;

		return new Layout(outputWidth, outputHeight, worldWidth, worldHeight, padX, padY, scaleX, scaleY, active);
	}

	/**
	 * Expands vertical FOV so the central outputHeight pixels preserve exact 1:1 angular density:
	 * tan(expandedFovY / 2) = scaleY * tan(baseFovY / 2).
	 * Because world aspect is (worldWidth / worldHeight) = (scaleX / scaleY) * (outputWidth / outputHeight),
	 * horizontal tan(fovX / 2) automatically scales by exact scaleX with zero anamorphic distortion.
	 */
	public static float expandVerticalFovDeg(float baseFovYDeg, float scaleY) {
		if (scaleY <= 1.00001f || baseFovYDeg <= 0.0f) {
			return baseFovYDeg;
		}
		double clampedBase = Math.max(1.0, Math.min(170.0, baseFovYDeg));
		double halfRad = Math.toRadians(clampedBase * 0.5);
		double expandedDeg = Math.toDegrees(2.0 * Math.atan(scaleY * Math.tan(halfRad)));
		return (float) Math.max(1.0, Math.min(MAX_EXPANDED_FOV_DEG, expandedDeg));
	}
}
