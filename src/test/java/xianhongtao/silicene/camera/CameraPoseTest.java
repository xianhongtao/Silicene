package xianhongtao.silicene.camera;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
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
	void cameraPreRotationSuppressesOvershootOnAbruptStopAndDeceleration() {
		CameraPreRotation predictor = new CameraPreRotation();
		long t0 = 2_000_000_000L;
		predictor.recordMeasuredFrameAgeNanos(50_000_000L, t0);

		// Fast flick at 500 deg/s for 10 ms.
		for (int ms = 0; ms < 10; ms++) {
			predictor.recordDelta(0.5f, 0.0f, t0 + ms * 1_000_000L);
		}
		CameraPreRotation.Offset peak = predictor.computeOffset(t0 + 9_000_000L, 1.0f);
		assertTrue(peak.yawDeltaDeg() > 20.0f, "Expected strong peak flick pre-rotation, got " + peak.yawDeltaDeg());

		// Rapid braking: mouse slows to 50 deg/s for 7 ms (ms = 10..16).
		for (int ms = 10; ms <= 16; ms++) {
			predictor.recordDelta(0.05f, 0.0f, t0 + ms * 1_000_000L);
		}
		CameraPreRotation.Offset braking = predictor.computeOffset(t0 + 16_000_000L, 1.0f);
		assertTrue(
				braking.yawDeltaDeg() < 1.0f,
				"Expected quadratic braking to suppress overshoot below 1 deg, got " + braking.yawDeltaDeg());

		// Full abrupt stop: 5 ms of silence must snap pre-rotation cleanly to zero.
		CameraPreRotation.Offset stopped = predictor.computeOffset(t0 + 21_000_000L, 1.0f);
		assertEquals(0.0f, stopped.yawDeltaDeg(), 1e-5f);
	}

	@Test
	void relativeTranslationPreservesPrecisionAtHighWorldCoordinates() {
		double base = 10_000_000.0;
		CameraPose src =
				new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L, base, 64.0, -base, null, null, 1L);
		CameraPose dst = new CameraPose(
				0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 2L, 2L, base + 0.125, 64.25, -base - 0.5, null, null, 1L);

		Vector3f delta = CameraPose.computeRelativeTranslation(src, dst, new Vector3f());
		assertEquals(-0.125f, delta.x, 1e-6f);
		assertEquals(-0.25f, delta.y, 1e-6f);
		assertEquals(0.5f, delta.z, 1e-6f);
	}

	@Test
	void worldViewRotationMatchesMinecraftForwardSouthConvention() {
		// In Minecraft, yaw=0, pitch=0 looks toward +Z (South), which maps to -Z in view space.
		CameraPose pose = new CameraPose(0.0f, 0.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L);
		Matrix4f viewRot = pose.computeWorldViewRotationMatrix(new Matrix4f());

		Vector4f south = viewRot.transform(new Vector4f(0.0f, 0.0f, 10.0f, 1.0f));
		assertEquals(0.0f, south.x, 1e-5f);
		assertEquals(0.0f, south.y, 1e-5f);
		assertEquals(-10.0f, south.z, 1e-5f);
	}

	@Test
	void nominalProjectionScalesOverscanBackToOutputFov() {
		Matrix4f worldProj =
				new Matrix4f().setPerspective((float) Math.toRadians(90.0), 16.0f / 9.0f, 0.05f, 100.0f, true);
		Matrix4f nominal = CameraPose.computeNominalProjection(worldProj, 1.2f, 1.15f, new Matrix4f());
		assertEquals(worldProj.m00() * 1.2f, nominal.m00(), 1e-5f);
		assertEquals(worldProj.m11() * 1.15f, nominal.m11(), 1e-5f);
		assertEquals(worldProj.m22(), nominal.m22(), 1e-5f);
		assertEquals(worldProj.m32(), nominal.m32(), 1e-5f);
	}

	@Test
	void reanchorPreservingPendingRawEliminatesDriftWithoutSnapBack() {
		PoseSampler sampler = new PoseSampler();
		sampler.updateFromGameAngles(10.0f, 0.0f, true);
		sampler.setRawInputActive(true);

		// Simulate 12 deg raw input accumulated while ignoreFirstMove dropped it from player.getYRot().
		sampler.addRawMouseAngleDelta(-12.0f, 3.0f);
		assertEquals(-2.0f, sampler.getLatestPose().yawDeg(), 1e-5f);

		// On Camera.setRotation, base camera yaw is still 10.0 and only -0.5 deg arrived after drain.
		// Re-anchoring must eliminate the 12 deg drift while preserving the -0.5 deg live pending delta.
		CameraPose synced = sampler.reanchorPreservingPendingRaw(10.0f, 0.0f, -0.5f, 0.25f);
		assertEquals(9.5f, synced.yawDeg(), 1e-5f);
		assertEquals(0.25f, synced.pitchDeg(), 1e-5f);
	}

	@Test
	void decoupledCameraBaseAnglesTakePrecedenceOverEntityFallbackAndResetOnDiscontinuity() {
		PoseSampler sampler = new PoseSampler();

		// Before any Camera.setRotation sample, fallback entity rotation is used.
		CameraPose initial = sampler.reanchorToLastCameraBaseOrFallback(180.0f, 15.0f);
		assertEquals(180.0f, initial.yawDeg(), 1e-5f);
		assertEquals(15.0f, initial.pitchDeg(), 1e-5f);

		// Simulate a free-camera mod (e.g. elytra autopilot cameraDecoupled):
		// entity faces (180, 15) while mainCamera looks at (45, -10).
		sampler.recordCameraBaseAngles(45.0f, -10.0f);
		sampler.setRawInputActive(true);
		sampler.reanchorPreservingPendingRaw(45.0f, -10.0f, 0.0f, 0.0f);

		// Raw mouse moves +4.0 yaw, -1.5 pitch: +3.0/-1.0 drained into free camera, +1.0/-0.5 still pending.
		sampler.addRawMouseAngleDelta(3.0f, -1.0f);
		sampler.addRawMouseAngleDelta(1.0f, -0.5f);
		assertEquals(49.0f, sampler.getLatestPose().yawDeg(), 1e-5f);
		assertEquals(-11.5f, sampler.getLatestPose().pitchDeg(), 1e-5f);

		// Next Camera.setRotation sees updated free camera (48, -11) with pending (+1.0, -0.5):
		// zero double-counting and zero snap-back toward entity (180, 15).
		sampler.recordCameraBaseAngles(48.0f, -11.0f);
		CameraPose afterSetRotation = sampler.reanchorPreservingPendingRaw(48.0f, -11.0f, 1.0f, -0.5f);
		assertEquals(49.0f, afterSetRotation.yawDeg(), 1e-5f);
		assertEquals(-11.5f, afterSetRotation.pitchDeg(), 1e-5f);

		// GUI open/close or raw-input toggle must re-anchor to last mainCamera base (48, -11), not entity (180, 15).
		sampler.setRawInputActive(false);
		CameraPose onToggleOff = sampler.reanchorToLastCameraBaseOrFallback(180.0f, 15.0f);
		assertEquals(48.0f, onToggleOff.yawDeg(), 1e-5f);
		assertEquals(-11.0f, onToggleOff.pitchDeg(), 1e-5f);

		// Teleport / dimension switch / camera entity change invalidates cached camera base angles
		// so re-anchoring falls back to the new entity rotation until the next Camera.setRotation.
		sampler.incrementContinuityEpoch();
		CameraPose afterTeleport = sampler.reanchorToLastCameraBaseOrFallback(-90.0f, 5.0f);
		assertEquals(-90.0f, afterTeleport.yawDeg(), 1e-5f);
		assertEquals(5.0f, afterTeleport.pitchDeg(), 1e-5f);
	}

	@Test
	void twoPointSkyRayCancelsBobViewTranslationInReversedZProjection() {
		// Reversed-Z perspective (zFar=256, zNear=0.05) with bobView translation + roll/pitch baked in.
		Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
		Matrix4f bob = new Matrix4f()
				.translate(0.05f, -0.05f, 0.0f)
				.rotateZ((float) Math.toRadians(3.0))
				.rotateX((float) Math.toRadians(5.0));
		Matrix4f viewRot = new CameraPose(35.0f, -12.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L)
				.computeWorldViewRotationMatrix(new Matrix4f());
		Matrix4f vp = new Matrix4f(proj).mul(bob).mul(viewRot);
		Matrix4f invVp = new Matrix4f(vp).invert();

		float ndcX = -0.4f;
		float ndcY = 0.6f;
		Vector4f hNear = invVp.transform(new Vector4f(ndcX, ndcY, 0.5f, 1.0f));
		Vector4f hFar = invVp.transform(new Vector4f(ndcX, ndcY, 0.01f, 1.0f));
		Vector3f pNear = new Vector3f(hNear.x / hNear.w, hNear.y / hNear.w, hNear.z / hNear.w);
		Vector3f pFar = new Vector3f(hFar.x / hFar.w, hFar.y / hFar.w, hFar.z / hFar.w);
		Vector3f dir = pFar.sub(pNear, new Vector3f());

		Vector4f reprojected = vp.transform(new Vector4f(dir.x, dir.y, dir.z, 0.0f));
		assertTrue(reprojected.w > 0.0f);
		assertEquals(ndcX, reprojected.x / reprojected.w, 1e-4f);
		assertEquals(ndcY, reprojected.y / reprojected.w, 1e-4f);
	}

	@Test
	void preservedTargetViewRotationKeepsIrisViewBobbingIntact() {
		Matrix4f bob = new Matrix4f()
				.translate(0.05f, -0.04f, 0.0f)
				.rotateZ((float) Math.toRadians(3.0))
				.rotateX((float) Math.toRadians(4.0));
		CameraPose baseRender = new CameraPose(20.0f, -5.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L);
		Matrix4f srcEuler = baseRender.computeEulerWorldViewRotationMatrix(new Matrix4f());
		Matrix4f irisBobbedView = new Matrix4f(bob).mul(srcEuler);

		CameraPose renderPose = new CameraPose(
				20.0f, -5.0f, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L, 0.0, 64.0, 0.0, irisBobbedView, null, 1L);
		CameraPose presentPose =
				new CameraPose(30.0f, -5.0f, 0.0f, 70.0f, 16.0f / 9.0f, 2L, 2L, 0.0, 64.0, 0.2, null, null, 1L);

		Matrix4f srcOut = new Matrix4f();
		Matrix4f dstOut = new Matrix4f();
		CameraPose.computePreservedTargetViewRotation(renderPose, presentPose, srcOut, dstOut);

		Matrix4f expectedDst = new Matrix4f(bob).mul(presentPose.computeEulerWorldViewRotationMatrix(new Matrix4f()));
		assertTrue(dstOut.equals(expectedDst, 1e-5f), "Expected dstViewRot to preserve bobView matrix");
	}

	@Test
	void thirdPersonOrbitPositionMatchesMinecraftMoveAndKeepsPivotCentered() {
		double pivotX = 12.5;
		double pivotY = 66.62;
		double pivotZ = -48.25;
		float dist = 4.0f;
		float[][] angles = {
			{0.0f, 0.0f}, // Third-person back, facing +Z
			{180.0f, 0.0f}, // Third-person front (mirrored), facing -Z
			{90.0f, 30.0f}, // Back, looking down-west
			{270.0f, -30.0f}, // Front (mirrored), looking up-east
			{-137.5f, 42.25f}, // Arbitrary diagonal
			{42.5f, -42.25f} // Mirrored counterpart
		};

		double[] out = new double[3];
		for (float[] pair : angles) {
			float yaw = pair[0];
			float pitch = pair[1];
			PoseSampler.computeOrbitCameraPosition(pivotX, pivotY, pivotZ, yaw, pitch, dist, out);

			// Ground truth from Minecraft Camera.setRotation + Camera.move(-dist, 0, 0).
			Quaternionf qMc = new Quaternionf()
					.rotationYXZ((float) Math.PI - (float) Math.toRadians(yaw), -(float) Math.toRadians(pitch), 0.0f);
			Vector3f mcOffset = new Vector3f(0.0f, 0.0f, dist).rotate(qMc);
			assertEquals(pivotX + mcOffset.x, out[0], 1e-4);
			assertEquals(pivotY + mcOffset.y, out[1], 1e-4);
			assertEquals(pivotZ + mcOffset.z, out[2], 1e-4);

			// Pivot relative to camera must project strictly to (0, 0, -dist) in view space.
			CameraPose pose = new CameraPose(
					yaw, pitch, 0.0f, 70.0f, 16.0f / 9.0f, 1L, 1L, out[0], out[1], out[2], null, null, 1L);
			Matrix4f viewRot = pose.computeWorldViewRotationMatrix(new Matrix4f());
			Vector4f pivotInView = viewRot.transform(new Vector4f(
					(float) (pivotX - out[0]), (float) (pivotY - out[1]), (float) (pivotZ - out[2]), 1.0f));
			assertEquals(0.0f, pivotInView.x, 1e-4f);
			assertEquals(0.0f, pivotInView.y, 1e-4f);
			assertEquals(-dist, pivotInView.z, 1e-4f);
		}
	}

	@Test
	void poseSamplerOrbitsAroundPivotDuringRawRotationAndSmoothedTicks() {
		PoseSampler sampler = new PoseSampler();
		sampler.updateFromGameAngles(0.0f, 0.0f, true);
		sampler.setRawInputActive(true);
		// Third-person back at pivot (10, 64, 20), yaw=0 -> cam at (10, 64, 16)
		sampler.updateLatestCameraGeometry(10.0, 64.0, 20.0, 10.0, 64.0, 16.0, true, 4.0f);

		// Raw mouse rotates +90 deg yaw (facing -X): camera must orbit to (14, 64, 20), NOT stay at (10, 64, 16).
		CameraPose orbited = sampler.addRawMouseAngleDelta(90.0f, 0.0f);
		assertEquals(90.0f, orbited.yawDeg(), 1e-4f);
		assertEquals(14.0, orbited.posX(), 1e-4);
		assertEquals(64.0, orbited.posY(), 1e-4);
		assertEquals(20.0, orbited.posZ(), 1e-4);

		// Record 2 smoothed tick pivot positions moving +Z: samplePresentPose must orbit around the smoothed pivot.
		long t0 = 1_000_000_000L;
		long tickNs = TickTrajectoryBuffer.NOMINAL_TICK_NANOS;
		sampler.recordTickPosition(10.0, 64.0, 20.0, 70.0f, CameraEffects.NONE, t0);
		sampler.recordTickPosition(10.0, 64.0, 22.0, 70.0f, CameraEffects.NONE, t0 + tickNs);
		CameraPose midSmoothed = sampler.samplePresentPose(t0 + tickNs + 25_000_000L);
		assertEquals(14.0, midSmoothed.posX(), 1e-3);
		assertEquals(64.0, midSmoothed.posY(), 1e-3);
		assertTrue(
				midSmoothed.posZ() > 20.5 && midSmoothed.posZ() < 21.5,
				"Expected mid-tick smoothed Z in (20.5, 21.5), got " + midSmoothed.posZ());

		CameraPose endSmoothed = sampler.samplePresentPose(t0 + 3L * tickNs);
		assertEquals(14.0, endSmoothed.posX(), 1e-3);
		assertEquals(64.0, endSmoothed.posY(), 1e-3);
		assertEquals(22.0, endSmoothed.posZ(), 1e-3);

		// Perspective switch increments continuityEpoch, clearing stale orbit state and trajectory buffer.
		sampler.incrementContinuityEpoch();
		sampler.updateLatestPosition(10.0, 64.0, 22.0);
		CameraPose firstPerson = sampler.samplePresentPose(t0 + 4L * tickNs);
		assertEquals(10.0, firstPerson.posX(), 1e-4);
		assertEquals(64.0, firstPerson.posY(), 1e-4);
		assertEquals(22.0, firstPerson.posZ(), 1e-4);
	}

	@Test
	void sdlEventWatchTracksPendingMotionDeltasCleanly() {
		SdlEventWatchMouseInput input = new SdlEventWatchMouseInput();
		float[] seen = new float[2];
		input.setConsumerForTest((dYaw, dPitch) -> {
			seen[0] += dYaw;
			seen[1] += dPitch;
		});
		input.setActive(true, 0.25f, -0.5f);

		input.onRelativeMotion(10.0f, 4.0f);
		assertEquals(2.5f, seen[0], 1e-5f);
		assertEquals(-2.0f, seen[1], 1e-5f);

		float[] pending = new float[2];
		input.getPendingAngleDeltas(pending);
		assertEquals(2.5f, pending[0], 1e-5f);
		assertEquals(-2.0f, pending[1], 1e-5f);

		// Main thread consumes part of the motion; only the remaining unconsumed delta stays pending.
		input.onMainThreadConsumedMovement(6.0, 4.0);
		input.getPendingAngleDeltas(pending);
		assertEquals(1.0f, pending[0], 1e-5f);
		assertEquals(0.0f, pending[1], 1e-5f);

		// Deactivating clears pending counts and suppresses subsequent deltas.
		input.setActive(false, 0.0f, 0.0f);
		input.onRelativeMotion(20.0f, 20.0f);
		input.getPendingAngleDeltas(pending);
		assertEquals(0.0f, pending[0], 1e-5f);
		assertEquals(0.0f, pending[1], 1e-5f);
	}
}
