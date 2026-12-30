package xianhongtao.silicene.camera;

import org.joml.Matrix3f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import xianhongtao.silicene.warp.OverscanController;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CameraPoseTest {
	@Test
	void identicalPosesProduceIdentityMatrix() {
		CameraPose pose = new CameraPose(35.0f, -15.0f, 0.0f, 70.0f, 16.0f / 9.0f, 100L, 1L);
		Matrix3f rel = CameraPose.computeRelativeRotation(pose, pose, new Matrix3f());
		Matrix3f identity = new Matrix3f().identity();
		assertTrue(rel.equals(identity, 1e-5f));
	}

	@Test
	void turningRightMapsForwardRayToPositiveXInRenderSpace() {
		CameraPose renderPose = new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 100L, 1L);
		CameraPose targetPose = new CameraPose(10.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 200L, 2L);
		Matrix3f rel = CameraPose.computeRelativeRotation(renderPose, targetPose, new Matrix3f());

		Vector3f ray = new Vector3f(0.0f, 0.0f, -1.0f).mul(rel);
		assertTrue(ray.x > 0.1f, "Expected positive X, got " + ray.x);
		assertEquals(0.0f, ray.y, 1e-5f);
		assertTrue(ray.z < -0.9f, "Expected negative Z, got " + ray.z);
	}

	@Test
	void lookingDownMapsForwardRayToNegativeYInRenderSpace() {
		CameraPose renderPose = new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 100L, 1L);
		CameraPose targetPose = new CameraPose(0.0f, 10.0f, 0.0f, 70.0f, 16.0f / 9.0f, 200L, 2L);
		Matrix3f rel = CameraPose.computeRelativeRotation(renderPose, targetPose, new Matrix3f());

		Vector3f ray = new Vector3f(0.0f, 0.0f, -1.0f).mul(rel);
		assertEquals(0.0f, ray.x, 1e-5f);
		assertTrue(ray.y < -0.1f, "Expected negative Y, got " + ray.y);
		assertTrue(ray.z < -0.9f, "Expected negative Z, got " + ray.z);
	}

	@Test
	void poseSamplerPreservesFovAndAspectOnAngleUpdate() {
		PoseSampler sampler = new PoseSampler();
		sampler.recordWorldRenderPose(new CameraPose(10.0f, 5.0f, 0.0f, 90.0f, 2.0f, 1L, 0L));
		CameraPose updated = sampler.updateLatestAngles(12.5f, -3.0f);

		assertEquals(12.5f, updated.yawDeg(), 1e-5f);
		assertEquals(-3.0f, updated.pitchDeg(), 1e-5f);
		assertEquals(90.0f, updated.fovYDeg(), 1e-5f);
		assertEquals(2.0f, updated.aspect(), 1e-5f);
		assertEquals(updated, sampler.getLatestPose());
	}

	@Test
	void poseSamplerAccumulatesRawDeltaAndReanchorsCleanly() {
		PoseSampler sampler = new PoseSampler();
		sampler.updateLatestAngles(10.0f, 80.0f);

		CameraPose afterRaw = sampler.addRawMouseAngleDelta(3.5f, 25.0f);
		assertEquals(13.5f, afterRaw.yawDeg(), 1e-5f);
		assertEquals(90.0f, afterRaw.pitchDeg(), 1e-5f);

		// Main-thread anchor resets accumulated raw delta without double-counting.
		CameraPose reanchored = sampler.updateLatestAngles(14.0f, 85.0f);
		assertEquals(14.0f, reanchored.yawDeg(), 1e-5f);
		assertEquals(85.0f, reanchored.pitchDeg(), 1e-5f);
	}

	@Test
	void poseSamplerRawInputIgnoresStaleGameUpdatesButReanchorsOnTeleportOrForce() {
		PoseSampler sampler = new PoseSampler();
		sampler.updateFromGameAngles(10.0f, 0.0f, true);
		sampler.setRawInputActive(true);

		CameraPose afterRaw = sampler.addRawMouseAngleDelta(3.5f, 2.0f);
		assertEquals(13.5f, afterRaw.yawDeg(), 1e-5f);
		assertEquals(2.0f, afterRaw.pitchDeg(), 1e-5f);

		// Older SDL3 angle within teleport threshold MUST NOT snap back or zero rawDelta.
		CameraPose ignored = sampler.updateFromGameAngles(11.0f, 0.5f, false);
		assertEquals(13.5f, ignored.yawDeg(), 1e-5f);
		assertEquals(2.0f, ignored.pitchDeg(), 1e-5f);

		// Large jump (>25 deg) simulates teleport/portal and DOES re-anchor.
		CameraPose teleported = sampler.updateFromGameAngles(90.0f, -5.0f, false);
		assertEquals(90.0f, teleported.yawDeg(), 1e-5f);
		assertEquals(-5.0f, teleported.pitchDeg(), 1e-5f);

		// Explicit force re-anchor always resets anchor and clears raw delta.
		sampler.addRawMouseAngleDelta(4.0f, 1.0f);
		CameraPose forced = sampler.updateFromGameAngles(91.0f, -4.0f, true);
		assertEquals(91.0f, forced.yawDeg(), 1e-5f);
		assertEquals(-4.0f, forced.pitchDeg(), 1e-5f);
	}

	@Test
	void overscanCenterCropMapsExactTexelCentersAndAsymmetricHorizontalFov() {
		// Asymmetric overscan: +30% horizontal, +0% vertical on 1920x1080.
		OverscanController.Layout asym = OverscanController.compute(1920, 1080, 30, 0, 16384);
		assertTrue(asym.active());
		assertEquals(1920 + 2 * asym.cropOffsetX(), asym.worldWidth());
		assertEquals(1080, asym.worldHeight());
		assertEquals(0, asym.cropOffsetY());

		// Check expanded perspective aspect identity: tan(expandedFovY/2) * worldAspect == scaleX * tan(baseFovY/2) *
		// outAspect.
		float baseFovY = 90.0f;
		float expandedFovY = OverscanController.expandVerticalFovDeg(baseFovY, asym.scaleY());
		assertEquals(baseFovY, expandedFovY, 1e-4f);
		double tanY0 = Math.tan(Math.toRadians(baseFovY * 0.5));
		double tanX0 = tanY0 * (1920.0 / 1080.0);
		double tanYWorld = Math.tan(Math.toRadians(expandedFovY * 0.5));
		double tanXWorld = tanYWorld * ((double) asym.worldWidth() / (double) asym.worldHeight());
		assertEquals(asym.scaleX() * tanX0, tanXWorld, 1e-5);

		// Check reproject_3dof.comp UV formula hits exact texel center (px + cropOffset + 0.5) / worldSize at identity
		// rotation.
		OverscanController.Layout both = OverscanController.compute(1920, 1080, 20, 40, 16384);
		int px = 960;
		int py = 540;
		double ndcX = ((px + 0.5) / both.outputWidth()) * 2.0 - 1.0;
		double ndcY = ((py + 0.5) / both.outputHeight()) * 2.0 - 1.0;
		double srcUvX = (ndcX * 0.5 + 0.5) / both.scaleX() + ((double) both.cropOffsetX() / both.worldWidth());
		double srcUvY = (ndcY * 0.5 + 0.5) / both.scaleY() + ((double) both.cropOffsetY() / both.worldHeight());
		assertEquals((px + both.cropOffsetX() + 0.5) / both.worldWidth(), srcUvX, 1e-6);
		assertEquals((py + both.cropOffsetY() + 0.5) / both.worldHeight(), srcUvY, 1e-6);

		// Verify edge of overscan margin maps exactly to UV 0.0 and 1.0.
		double rightEdgeUv =
				(both.scaleX() * 0.5 + 0.5) / both.scaleX() + ((double) both.cropOffsetX() / both.worldWidth());
		double leftEdgeUv =
				(-both.scaleX() * 0.5 + 0.5) / both.scaleX() + ((double) both.cropOffsetX() / both.worldWidth());
		assertEquals(1.0, rightEdgeUv, 1e-6);
		assertEquals(0.0, leftEdgeUv, 1e-6);
	}

	@Test
	void cameraPreRotationUsesMeasuredFrameAgeHandlesFastFlickAndReversal() {
		CameraPreRotation predictor = new CameraPreRotation();
		long t0 = 1_000_000_000L;

		// Simulate 42 FPS world (24 ms frame interval) with 60 ms real end-to-end display age.
		predictor.recordWorldFrameDurationNanos(24_000_000L);
		predictor.recordMeasuredFrameAgeNanos(60_000_000L, t0);

		// Fresh 5 ms flick from rest at 500 deg/s (0.5 deg per 1 ms sample).
		for (int ms = 0; ms <= 5; ms++) {
			predictor.recordDelta(0.5f, 0.0f, t0 + ms * 1_000_000L);
		}
		CameraPreRotation.Offset flickOffset = predictor.computeOffset(t0 + 5_000_000L, 1.0f);
		// Effective velocity ~500-600 deg/s * 0.060 s should produce ~25-35 deg (NOT old 12 deg cap or 3.5x
		// underestimated!).
		assertTrue(
				flickOffset.yawDeltaDeg() >= 22.0f
						&& flickOffset.yawDeltaDeg() <= CameraPreRotation.MAX_PRE_ROTATION_YAW_DEG,
				"Expected strong flick pre-rotation [22, 35] deg, got " + flickOffset.yawDeltaDeg());

		// Immediate direction reversal must flip sign on the very next sample without opposite-side lag.
		long tRev = t0 + 7_000_000L;
		predictor.recordDelta(-0.8f, 0.0f, tRev);
		predictor.recordDelta(-0.8f, 0.0f, tRev + 1_000_000L);
		CameraPreRotation.Offset revOffset = predictor.computeOffset(tRev + 2_000_000L, 1.0f);
		assertTrue(
				revOffset.yawDeltaDeg() < -5.0f,
				"Expected immediate negative reversal, got " + revOffset.yawDeltaDeg());

		// After >24 ms idle, offset must snap back to ZERO.
		CameraPreRotation.Offset idleOffset = predictor.computeOffset(tRev + 30_000_000L, 1.0f);
		assertEquals(0.0f, idleOffset.yawDeltaDeg(), 1e-5f);
		assertEquals(0.0f, idleOffset.pitchDeltaDeg(), 1e-5f);
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void win32RawMouseInputRegistersAndStopsCleanly() throws InterruptedException {
		Win32RawMouseInput input = new Win32RawMouseInput();
		try {
			input.start((dYaw, dPitch) -> {});
			long deadline = System.nanoTime() + 500_000_000L;
			while (!input.isStarted() && System.nanoTime() < deadline) {
				Thread.sleep(10L);
			}
			assertTrue(input.isStarted(), "Expected Win32RawMouseInput to register WM_INPUT successfully");
		} finally {
			input.stop();
		}
	}
}
