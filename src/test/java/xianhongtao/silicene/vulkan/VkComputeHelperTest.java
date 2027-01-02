package xianhongtao.silicene.vulkan;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class VkComputeHelperTest {

	@Test
	void computeWorkgroupCountGuardsNonPositiveInputs() {
		assertEquals(0, VkComputeHelper.computeWorkgroupCount(0, 16));
		assertEquals(0, VkComputeHelper.computeWorkgroupCount(-5, 16));
		assertEquals(0, VkComputeHelper.computeWorkgroupCount(1280, 0));
		assertEquals(1, VkComputeHelper.computeWorkgroupCount(1, 16));
		assertEquals(80, VkComputeHelper.computeWorkgroupCount(1280, 16));
		assertEquals(81, VkComputeHelper.computeWorkgroupCount(1281, 16));
	}

	@Test
	void sanitizeFiniteReplacesNanAndInfinityWithFallback() {
		assertEquals(2.5f, VkComputeHelper.sanitizeFinite(2.5f, 1.0f));
		assertEquals(1.0f, VkComputeHelper.sanitizeFinite(Float.NaN, 1.0f));
		assertEquals(0.0f, VkComputeHelper.sanitizeFinite(Float.POSITIVE_INFINITY, 0.0f));
		assertEquals(-1.0f, VkComputeHelper.sanitizeFinite(Float.NEGATIVE_INFINITY, -1.0f));
	}

	@Test
	void writeSanitizedMatrixFallsBackToFullIdentityOnAnyNonFiniteEntry() {
		Matrix4f dirty = new Matrix4f(
				Float.NaN,
				2.0f,
				Float.POSITIVE_INFINITY,
				0.0f,
				0.0f,
				Float.NEGATIVE_INFINITY,
				0.0f,
				3.0f,
				0.0f,
				0.0f,
				4.0f,
				0.0f,
				5.0f,
				0.0f,
				0.0f,
				Float.NaN);
		ByteBuffer buf = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
		VkComputeHelper.writeSanitizedMatrix(dirty, 0, buf);

		for (int i = 0; i < 16; i++) {
			float expected = (i % 5 == 0) ? 1.0f : 0.0f;
			assertEquals(expected, buf.getFloat(i * 4));
		}

		Matrix4f clean = new Matrix4f().translation(5.0f, 6.0f, 7.0f).scale(2.0f, 3.0f, 4.0f);
		VkComputeHelper.writeSanitizedMatrix(clean, 0, buf);
		assertEquals(2.0f, buf.getFloat(0));
		assertEquals(3.0f, buf.getFloat(20));
		assertEquals(4.0f, buf.getFloat(40));
		assertEquals(5.0f, buf.getFloat(48));
		assertEquals(6.0f, buf.getFloat(52));
		assertEquals(7.0f, buf.getFloat(56));
		assertEquals(1.0f, buf.getFloat(60));
	}
}
