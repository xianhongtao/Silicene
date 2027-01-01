package xianhongtao.silicene.camera;

import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Pure-Java snapshot of Minecraft's camera view-space effects ({@code bobHurt}, {@code bobView},
 * and {@code nausea}/{@code portal} projection distortion) so the async reprojection thread can
 * interpolate them smoothly at 180Hz+ without touching vanilla rendering.
 */
public record CameraEffects(
		boolean bobViewEnabled,
		float walkDist,
		float bob,
		float hurtTime,
		int hurtDuration,
		float hurtDir,
		float damageTiltStrength,
		boolean isDeadOrDying,
		float deathTime,
		float distortionStrength,
		float spinAngleDeg) {

	public static final CameraEffects NONE =
			new CameraEffects(false, 0.0f, 0.0f, 0.0f, 0, 0.0f, 0.0f, false, 0.0f, 0.0f, 0.0f);

	private static final float INV_SQRT2 = (float) (Math.sqrt(2.0) * 0.5);
	private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);

	public boolean isActive() {
		return (this.bobViewEnabled && Math.abs(this.bob) > 1.0e-5f)
				|| this.hurtTime > 0.0f
				|| this.isDeadOrDying
				|| this.distortionStrength > 1.0e-5f;
	}

	/**
	 * Linearly interpolates between two tick snapshots {@code a} and {@code b} at factor {@code alpha in [0, 1]}.
	 */
	public static CameraEffects lerp(CameraEffects a, CameraEffects b, float alpha) {
		if (a == null) {
			return b != null ? b : NONE;
		}
		if (b == null) {
			return a;
		}
		float t = Math.max(0.0f, Math.min(1.0f, alpha));
		float walkDist = a.walkDist + (b.walkDist - a.walkDist) * t;
		float bob = a.bob + (b.bob - a.bob) * t;
		// Do not interpolate hurtTime across a brand-new hit (0 -> 10) backwards; linear ramp up is smooth and safe.
		float hurtTime = a.hurtTime + (b.hurtTime - a.hurtTime) * t;
		int hurtDuration = b.hurtDuration > 0 ? b.hurtDuration : a.hurtDuration;
		float hurtDir = b.hurtTime > 0.0f ? b.hurtDir : a.hurtDir;
		float deathTime = a.deathTime + (b.deathTime - a.deathTime) * t;
		float distortion = a.distortionStrength + (b.distortionStrength - a.distortionStrength) * t;
		float spinAngle = a.spinAngleDeg + (b.spinAngleDeg - a.spinAngleDeg) * t;
		return new CameraEffects(
				b.bobViewEnabled,
				walkDist,
				bob,
				hurtTime,
				hurtDuration,
				hurtDir,
				b.damageTiltStrength,
				b.isDeadOrDying,
				deathTime,
				distortion,
				spinAngle);
	}

	/**
	 * Computes {@code M_bobHurt * M_bobView} matching Minecraft 26.4 {@code GameRenderer.bobHurt}
	 * and {@code GameRenderer.bobView}. When {@code includeTranslation} is {@code false}, only the
	 * rotational components are included (for 3DoF ray reprojection).
	 */
	public Matrix4f computeBobMatrix(boolean includeTranslation, Matrix4f dest) {
		dest.identity();
		// 1. bobHurt (death tilt + damage tilt)
		if (this.isDeadOrDying) {
			float dt = Math.min(this.deathTime, 20.0f);
			float deg = 40.0f - 8000.0f / (dt + 200.0f);
			dest.rotateZ(deg * DEG_TO_RAD);
		}
		if (this.hurtTime > 0.0f && this.hurtDuration > 0) {
			float f = this.hurtTime / (float) this.hurtDuration;
			float sinVal = (float) Math.sin((double) (f * f * f * f * (float) Math.PI));
			float tiltDeg = -sinVal * 14.0f * this.damageTiltStrength;
			dest.rotateY(-this.hurtDir * DEG_TO_RAD);
			dest.rotateZ(tiltDeg * DEG_TO_RAD);
			dest.rotateY(this.hurtDir * DEG_TO_RAD);
		}
		// 2. bobView (walking translation + Z roll + X pitch)
		if (this.bobViewEnabled && Math.abs(this.bob) > 1.0e-6f) {
			float phase = this.walkDist * (float) Math.PI;
			float sinP = (float) Math.sin(phase);
			float cosP = (float) Math.cos(phase);
			if (includeTranslation) {
				dest.translate(sinP * this.bob * 0.5f, -Math.abs(cosP * this.bob), 0.0f);
			}
			dest.rotateZ(sinP * this.bob * 3.0f * DEG_TO_RAD);
			dest.rotateX(Math.abs((float) Math.cos(phase - 0.2f) * this.bob) * 5.0f * DEG_TO_RAD);
		}
		return dest;
	}

	/**
	 * Computes {@code M_nausea} matching Minecraft 26.4 {@code GameRenderer.renderLevel}
	 * portal/nausea projection distortion.
	 */
	public Matrix4f computeDistortionMatrix(Matrix4f dest) {
		dest.identity();
		float f = this.distortionStrength;
		if (f <= 1.0e-5f) {
			return dest;
		}
		float g = 5.0f / (f * f + 5.0f) - f * 0.04f;
		g = g * g;
		if (g <= 1.0e-4f) {
			return dest;
		}
		Vector3f axis = new Vector3f(0.0f, INV_SQRT2, INV_SQRT2);
		float angleRad = this.spinAngleDeg * DEG_TO_RAD;
		dest.rotate(angleRad, axis);
		dest.scale(1.0f / g, 1.0f, 1.0f);
		dest.rotate(-angleRad, axis);
		return dest;
	}

	/**
	 * Computes the full combined effect matrix {@code M_bob * M_nausea}.
	 */
	public Matrix4f computeCombinedMatrix(boolean includeTranslation, Matrix4f dest) {
		computeBobMatrix(includeTranslation, dest);
		if (this.distortionStrength > 1.0e-5f) {
			Matrix4f dist = computeDistortionMatrix(new Matrix4f());
			dest.mul(dist);
		}
		return dest;
	}
}
