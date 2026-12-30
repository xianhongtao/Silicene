package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SpirvCompilerTest {
	@Test
	void compilesReproject3DofComputeShaderToValidSpirv() {
		assertValidSpirv(SpirvCompiler.compileComputeResource("assets/silicene/shaders/reproject_3dof.comp"));
	}

	@Test
	void compilesHandMaskDilateComputeShaderToValidSpirv() {
		assertValidSpirv(SpirvCompiler.compileComputeResource("assets/silicene/shaders/hand_mask_dilate.comp"));
	}

	private static void assertValidSpirv(byte[] spirv) {
		assertTrue(spirv.length >= 20, "SPIR-V binary too small: " + spirv.length);
		assertEquals(0, spirv.length % 4, "SPIR-V binary must be 4-byte aligned");

		// Little-endian SPIR-V magic number 0x07230203.
		assertEquals((byte) 0x03, spirv[0]);
		assertEquals((byte) 0x02, spirv[1]);
		assertEquals((byte) 0x23, spirv[2]);
		assertEquals((byte) 0x07, spirv[3]);
	}
}
