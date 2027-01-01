package xianhongtao.silicene.camera;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public record CameraPose(
		float yawDeg,
		float pitchDeg,
		float rollDeg,
		float fovYDeg,
		float aspect,
		long timestampNanos,
		long sequence,
		double posX,
		double posY,
		double posZ,
		Matrix4fc viewRotMatrix,
		Matrix4fc projMatrix,
		long continuityEpoch,
		CameraEffects effects) {

	public CameraPose(
			float yawDeg,
			float pitchDeg,
			float rollDeg,
			float fovYDeg,
			float aspect,
			long timestampNanos,
			long sequence) {
		this(
				yawDeg,
				pitchDeg,
				rollDeg,
				fovYDeg,
				aspect,
				timestampNanos,
				sequence,
				0.0,
				0.0,
				0.0,
				null,
				null,
				0L,
				CameraEffects.NONE);
	}

	public CameraPose(
			float yawDeg,
			float pitchDeg,
			float rollDeg,
			float fovYDeg,
			float aspect,
			long timestampNanos,
			long sequence,
			double posX,
			double posY,
			double posZ,
			Matrix4fc viewRotMatrix,
			Matrix4fc projMatrix,
			long continuityEpoch) {
		this(
				yawDeg,
				pitchDeg,
				rollDeg,
				fovYDeg,
				aspect,
				timestampNanos,
				sequence,
				posX,
				posY,
				posZ,
				viewRotMatrix,
				projMatrix,
				continuityEpoch,
				CameraEffects.NONE);
	}

	public CameraPose {
		viewRotMatrix = viewRotMatrix != null ? new Matrix4f(viewRotMatrix) : null;
		projMatrix = projMatrix != null ? new Matrix4f(projMatrix) : null;
		effects = effects != null ? effects : CameraEffects.NONE;
	}

	public boolean has6DofMatrices() {
		return this.projMatrix != null;
	}

	public CameraPose withEffects(CameraEffects newEffects) {
		return new CameraPose(
				this.yawDeg,
				this.pitchDeg,
				this.rollDeg,
				this.fovYDeg,
				this.aspect,
				this.timestampNanos,
				this.sequence,
				this.posX,
				this.posY,
				this.posZ,
				this.viewRotMatrix,
				this.projMatrix,
				this.continuityEpoch,
				newEffects);
	}

	public Quaternionf toOrientationQuaternion(Quaternionf dest) {
		return dest.rotationYXZ((float) Math.toRadians(-this.yawDeg), (float) Math.toRadians(-this.pitchDeg), (float)
				Math.toRadians(this.rollDeg));
	}

	/**
	 * Builds the world-to-view rotation matrix matching Minecraft 26.4 {@code Camera.getViewRotationMatrix}
	 * (where yaw=0 looks along +Z in world space, mapped to -Z in view space via a PI Y-rotation).
	 * Uses the captured {@code viewRotMatrix} if present (preserving any Iris-injected view bobbing).
	 */
	public Matrix4f computeWorldViewRotationMatrix(Matrix4f dest) {
		if (this.viewRotMatrix != null) {
			return dest.set(this.viewRotMatrix);
		}
		return computeEulerWorldViewRotationMatrix(dest);
	}

	/**
	 * Builds the pure Euler world-to-view rotation matrix from {@code (yawDeg, pitchDeg, rollDeg)}
	 * without any view-bobbing or hurt-tilt transform.
	 */
	public Matrix4f computeEulerWorldViewRotationMatrix(Matrix4f dest) {
		Quaternionf qMc = new Quaternionf()
				.rotationYXZ(
						(float) Math.PI - (float) Math.toRadians(this.yawDeg),
						-(float) Math.toRadians(this.pitchDeg),
						(float) Math.toRadians(this.rollDeg));
		return dest.rotation(qMc.conjugate());
	}

	/**
	 * Computes the target world-to-view matrix {@code V_dst = V_src * R_src^T * R_dst} so that any
	 * view-space local transform (such as Iris {@code bobView}/{@code bobHurt}) baked into
	 * {@code renderPose.viewRotMatrix} is preserved identically instead of being cancelled out.
	 */
	public static Matrix4f computePreservedTargetViewRotation(
			CameraPose renderPose, CameraPose presentPose, Matrix4f srcViewRotOut, Matrix4f dstViewRotOut) {
		renderPose.computeWorldViewRotationMatrix(srcViewRotOut);
		Matrix4f srcEuler = renderPose.computeEulerWorldViewRotationMatrix(new Matrix4f());
		Matrix4f dstEuler = presentPose.computeEulerWorldViewRotationMatrix(new Matrix4f());
		srcEuler.transpose();
		srcViewRotOut.mul(srcEuler, dstViewRotOut);
		return dstViewRotOut.mul(dstEuler);
	}

	/**
	 * Computes {@code srcPos - dstPos} in double precision on the CPU before converting to float3,
	 * preventing catastrophic cancellation at high world coordinates.
	 */
	public static Vector3f computeRelativeTranslation(CameraPose srcPose, CameraPose dstPose, Vector3f dest) {
		double dx = srcPose.posX - dstPose.posX;
		double dy = srcPose.posY - dstPose.posY;
		double dz = srcPose.posZ - dstPose.posZ;
		return dest.set((float) dx, (float) dy, (float) dz);
	}

	/**
	 * Computes the nominal (un-overscanned) projection matrix from a potentially overscanned world
	 * projection matrix by left-multiplying {@code diag(overscanScaleX, overscanScaleY, 1, 1)}.
	 */
	public static Matrix4f computeNominalProjection(
			Matrix4fc worldProj, float overscanScaleX, float overscanScaleY, Matrix4f dest) {
		dest.set(worldProj);
		if (overscanScaleX != 1.0f || overscanScaleY != 1.0f) {
			Matrix4f scale = new Matrix4f().scaling(overscanScaleX, overscanScaleY, 1.0f);
			scale.mul(dest, dest);
		}
		return dest;
	}

	public static Matrix3f computeRelativeRotation(CameraPose renderPose, CameraPose targetPose, Matrix3f dest) {
		Quaternionf qRender = renderPose.toOrientationQuaternion(new Quaternionf());
		Quaternionf qTarget = targetPose.toOrientationQuaternion(new Quaternionf());
		Quaternionf qRel = qRender.conjugate().mul(qTarget);
		return dest.set(qRel);
	}

	public static Matrix4f computeRelativeRotation4f(CameraPose renderPose, CameraPose targetPose, Matrix4f dest) {
		Matrix3f rel3 = computeRelativeRotation(renderPose, targetPose, new Matrix3f());
		return dest.identity().set3x3(rel3);
	}

	/**
	 * Computes the 3DoF ray transform {@code E_src * R_rel * E_dst^-1} incorporating 180Hz interpolated
	 * rotational view bobbing, damage tilt, and nausea/portal distortion.
	 */
	public static Matrix4f computeRelativeRotationWithEffects4f(
			CameraPose renderPose, CameraPose targetPose, Matrix4f dest) {
		computeRelativeRotation4f(renderPose, targetPose, dest);
		CameraEffects srcFx = renderPose.effects();
		CameraEffects dstFx = targetPose.effects();
		if (!srcFx.isActive() && !dstFx.isActive()) {
			return dest;
		}
		Matrix4f eSrc = srcFx.computeCombinedMatrix(false, new Matrix4f());
		Matrix4f eDstInv = dstFx.computeCombinedMatrix(false, new Matrix4f()).invert();
		eSrc.mul(dest, dest);
		return dest.mul(eDstInv);
	}

	public float tanHalfFovY() {
		float clamped = Math.max(1.0f, Math.min(179.0f, this.fovYDeg));
		return (float) Math.tan(Math.toRadians(clamped) * 0.5);
	}

	public float tanHalfFovX() {
		return tanHalfFovY() * Math.max(0.01f, this.aspect);
	}
}
