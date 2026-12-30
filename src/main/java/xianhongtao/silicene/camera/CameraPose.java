package xianhongtao.silicene.camera;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

public record CameraPose(
		float yawDeg, float pitchDeg, float rollDeg, float fovYDeg, float aspect, long timestampNanos, long sequence) {
	public Quaternionf toOrientationQuaternion(Quaternionf dest) {
		return dest.rotationYXZ((float) Math.toRadians(-this.yawDeg), (float) Math.toRadians(-this.pitchDeg), (float)
				Math.toRadians(this.rollDeg));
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

	public float tanHalfFovY() {
		float clamped = Math.max(1.0f, Math.min(179.0f, this.fovYDeg));
		return (float) Math.tan(Math.toRadians(clamped) * 0.5);
	}

	public float tanHalfFovX() {
		return tanHalfFovY() * Math.max(0.01f, this.aspect);
	}
}
