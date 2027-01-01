package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TrackedVkImageTest {

	@Test
	void undefinedToTransferDstEmitsExactTransition() {
		TrackedVkImage img = TrackedVkImage.wrapExternal(10L, 0L, 1920, 1080, VK10.VK_IMAGE_LAYOUT_UNDEFINED);
		TrackedVkImage.BarrierPlan plan = img.planTransition(TrackedVkImage.Usage.TRANSFER_DST);

		assertTrue(plan.needed());
		assertEquals(VK10.VK_IMAGE_LAYOUT_UNDEFINED, plan.oldLayout());
		assertEquals(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, plan.newLayout());
		assertEquals(VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, plan.srcStage());
		assertEquals(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, plan.dstStage());
		assertEquals(0, plan.srcAccess());
		assertEquals(VK10.VK_ACCESS_TRANSFER_WRITE_BIT, plan.dstAccess());
	}

	@Test
	void readAfterSameReadInSameLayoutIsSkipped() {
		TrackedVkImage img = TrackedVkImage.wrapExternal(11L, 22L, 1280, 720, VK10.VK_IMAGE_LAYOUT_GENERAL);
		img.assumeState(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT,
				false);

		TrackedVkImage.BarrierPlan plan = img.planTransition(TrackedVkImage.Usage.GENERAL_COMPUTE_READ);
		assertFalse(plan.needed());
	}

	@Test
	void readAfterWriteInSameLayoutStillEmitsMemoryBarrier() {
		TrackedVkImage img = TrackedVkImage.wrapExternal(12L, 24L, 1280, 720, VK10.VK_IMAGE_LAYOUT_GENERAL);
		img.assumeState(
				VK10.VK_IMAGE_LAYOUT_GENERAL,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_WRITE_BIT,
				true);

		TrackedVkImage.BarrierPlan plan = img.planTransition(TrackedVkImage.Usage.GENERAL_TRANSFER_SRC);
		assertTrue(plan.needed());
		assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, plan.oldLayout());
		assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, plan.newLayout());
		assertEquals(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, plan.srcStage());
		assertEquals(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, plan.dstStage());
		assertEquals(VK10.VK_ACCESS_SHADER_WRITE_BIT, plan.srcAccess());
		assertEquals(VK10.VK_ACCESS_TRANSFER_READ_BIT, plan.dstAccess());
	}

	@Test
	void transferDstToPresentSrcCarriesWriteAccess() {
		TrackedVkImage img = TrackedVkImage.wrapExternal(13L, 0L, 1280, 720, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
		img.assumeState(
				VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
				true);

		TrackedVkImage.BarrierPlan plan = img.planTransition(TrackedVkImage.Usage.PRESENT_SRC);
		assertTrue(plan.needed());
		assertEquals(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, plan.oldLayout());
		assertEquals(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, plan.newLayout());
		assertEquals(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, plan.srcStage());
		assertEquals(VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, plan.dstStage());
		assertEquals(VK10.VK_ACCESS_TRANSFER_WRITE_BIT, plan.srcAccess());
		assertEquals(0, plan.dstAccess());
	}

	@Test
	void computeDispatchAndFiniteHelpersGuardInvalidInputs() {
		assertEquals(0, VkComputeHelper.computeWorkgroupCount(0, 16));
		assertEquals(0, VkComputeHelper.computeWorkgroupCount(-5, 16));
		assertEquals(0, VkComputeHelper.computeWorkgroupCount(128, 0));
		assertEquals(1, VkComputeHelper.computeWorkgroupCount(1, 16));
		assertEquals(1, VkComputeHelper.computeWorkgroupCount(16, 16));
		assertEquals(2, VkComputeHelper.computeWorkgroupCount(17, 16));

		assertEquals(1.5f, VkComputeHelper.sanitizeFinite(1.5f, 0.0f));
		assertEquals(0.0f, VkComputeHelper.sanitizeFinite(Float.NaN, 0.0f));
		assertEquals(1.0f, VkComputeHelper.sanitizeFinite(Float.POSITIVE_INFINITY, 1.0f));
		assertEquals(-1.0f, VkComputeHelper.sanitizeFinite(Float.NEGATIVE_INFINITY, -1.0f));
	}
}
