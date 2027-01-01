package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import xianhongtao.silicene.camera.CameraEffects;
import xianhongtao.silicene.camera.CameraPose;
import xianhongtao.silicene.warp.FrameMailbox;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

/**
 * Full-compute 6DoF reprojection and three-stage inpainting pipeline:
 * <ul>
 *     <li>Pass 1 ({@code warp_6dof_splat.comp}): forward depth splat + continuous-surface crack closing (current &amp; optional history).</li>
 *     <li>Pass 2 ({@code warp_6dof_init.comp}): reverse warp, Stage-1 history-frame backfill, and half-res JFA seed/barrier init.</li>
 *     <li>Pass 3 ({@code warp_6dof_jfa.comp}): Stage-2 half-res depth-barrier-aware JFA ping-pong (3-5 rounds).</li>
 *     <li>Pass 4 ({@code warp_6dof_composite.comp}): depth-isolated JFA lookup, color-guarded temporal fade, HUD composite, and output write.</li>
 * </ul>
 */
public final class Reprojection6DofPipeline {
	private static final String SPLAT_SHADER = "assets/silicene/shaders/warp_6dof_splat.comp";
	private static final String INIT_SHADER = "assets/silicene/shaders/warp_6dof_init.comp";
	private static final String JFA_SHADER = "assets/silicene/shaders/warp_6dof_jfa.comp";
	private static final String COMPOSITE_SHADER = "assets/silicene/shaders/warp_6dof_composite.comp";
	private static final int WORKGROUP_SIZE = 16;
	private static final int UBO_SIZE = 496;
	private static final int PUSH_INT_SIZE = 4;
	private static final float SKY_DEPTH_EPS = 1.0e-5f;
	private static final float DEPTH_TOLERANCE = 0.08f;
	private static final float TEMPORAL_FADE_DURATION_MS = 40.0f;
	private static final float HISTORY_SPLAT_MIN_DIST = 0.06f;
	private static final boolean DEBUG_HOLES = Boolean.getBoolean("silicene.debug6DofHoles");

	public static final int FLAG_HUD_OVERLAY = 1;
	public static final int FLAG_HAND_MASK = 4;
	public static final int FLAG_FLIP_Y_OUTPUT = 8;
	public static final int FLAG_SWAP_RB = 16;
	public static final int FLAG_DEBUG_HOLES = 32;
	public static final int FLAG_HAS_HISTORY = 64;
	public static final int FLAG_HIST_HAND_MASK = 128;

	private long splatShaderModule;
	private long initShaderModule;
	private long jfaShaderModule;
	private long compositeShaderModule;
	private long linearSampler;
	private long nearestSampler;

	private long splatSetLayout;
	private long splatPipelineLayout;
	private long splatPipeline;

	private long initSetLayout;
	private long initPipelineLayout;
	private long initPipeline;

	private long jfaSetLayout;
	private long jfaPipelineLayout;
	private long jfaPipeline;

	private long compositeSetLayout;
	private long compositePipelineLayout;
	private long compositePipeline;

	private long descriptorPool;
	private long splatCurrSet;
	private long splatHistSet;
	private long initSet;
	private long jfaAtoBSet;
	private long jfaBtoASet;
	private long compositeSet;

	private long uboBuffer;
	private long uboAllocation;
	private long uboMappedAddress;

	// Resolution-dependent transient device-local resources
	private int allocatedOutputWidth;
	private int allocatedOutputHeight;
	private int allocatedHalfWidth;
	private int allocatedHalfHeight;
	private boolean transientImagesNeedInit;

	private long targetDepthBuffer;
	private long targetDepthAllocation;
	private long histTargetDepthBuffer;
	private long histTargetDepthAllocation;
	private long depthSsboSizeBytes;

	private long cleanWorldImage;
	private long cleanWorldAllocation;
	private long cleanWorldView;
	private long jfaSeedAImage;
	private long jfaSeedAAllocation;
	private long jfaSeedAView;
	private long jfaSeedBImage;
	private long jfaSeedBAllocation;
	private long jfaSeedBView;
	private long jfaBarrierImage;
	private long jfaBarrierAllocation;
	private long jfaBarrierView;
	private long temporalStateAImage;
	private long temporalStateAAllocation;
	private long temporalStateAView;
	private long temporalStateBImage;
	private long temporalStateBAllocation;
	private long temporalStateBView;

	// Temporal fade tracking (owned exclusively by async consumer thread)
	private boolean hasTemporalHistory;
	private boolean temporalWriteB;
	private long lastWorldSequence = -1L;
	private long lastContinuityEpoch = -1L;
	private long lastDispatchNanos;

	private final Matrix4f srcViewRotScratch = new Matrix4f();
	private final Matrix4f dstViewRotScratch = new Matrix4f();
	private final Matrix4f histViewRotScratch = new Matrix4f();
	private final Matrix4f dstProjScratch = new Matrix4f();
	private final Matrix4f srcViewProjScratch = new Matrix4f();
	private final Matrix4f srcInvViewProjScratch = new Matrix4f();
	private final Matrix4f dstViewProjScratch = new Matrix4f();
	private final Matrix4f dstInvViewProjScratch = new Matrix4f();
	private final Matrix4f histViewProjScratch = new Matrix4f();
	private final Matrix4f histInvViewProjScratch = new Matrix4f();
	private final Vector3f deltaPosScratch = new Vector3f();
	private final Vector3f histDeltaPosScratch = new Vector3f();

	public boolean isInitialized() {
		return this.splatPipeline != 0L
				&& this.initPipeline != 0L
				&& this.jfaPipeline != 0L
				&& this.compositePipeline != 0L
				&& this.uboBuffer != 0L;
	}

	public void init(VulkanDevice device) {
		if (isInitialized()) {
			return;
		}
		byte[] splatSpirv = SpirvCompiler.compileComputeResource(SPLAT_SHADER);
		byte[] initSpirv = SpirvCompiler.compileComputeResource(INIT_SHADER);
		byte[] jfaSpirv = SpirvCompiler.compileComputeResource(JFA_SHADER);
		byte[] compSpirv = SpirvCompiler.compileComputeResource(COMPOSITE_SHADER);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			this.splatShaderModule = createShaderModule(device, stack, splatSpirv);
			this.initShaderModule = createShaderModule(device, stack, initSpirv);
			this.jfaShaderModule = createShaderModule(device, stack, jfaSpirv);
			this.compositeShaderModule = createShaderModule(device, stack, compSpirv);

			this.linearSampler = createSampler(device, stack, VK10.VK_FILTER_LINEAR);
			this.nearestSampler = createSampler(device, stack, VK10.VK_FILTER_NEAREST);

			// Pass 1 (splat): 0=UBO, 1=worldDepth, 2=worldMask, 3=targetDepth SSBO; 4B push constant
			VkDescriptorSetLayoutBinding.Buffer splatBindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
			bind(splatBindings, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
			bind(splatBindings, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(splatBindings, 2, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(splatBindings, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
			this.splatSetLayout = createSetLayout(device, stack, splatBindings);
			this.splatPipelineLayout = createPipelineLayout(device, stack, this.splatSetLayout, PUSH_INT_SIZE);
			this.splatPipeline = createComputePipeline(device, stack, this.splatPipelineLayout, this.splatShaderModule);

			// Pass 2 (init): 0=UBO, 1..6=curr/hist color/depth/mask, 7..8=SSBOs, 9..12=cleanWorld/jfaA/jfaB/barrier
			VkDescriptorSetLayoutBinding.Buffer initBindings = VkDescriptorSetLayoutBinding.calloc(13, stack);
			bind(initBindings, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
			for (int i = 1; i <= 6; i++) {
				bind(initBindings, i, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			}
			bind(initBindings, 7, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
			bind(initBindings, 8, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
			for (int i = 9; i <= 12; i++) {
				bind(initBindings, i, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
			}
			this.initSetLayout = createSetLayout(device, stack, initBindings);
			this.initPipelineLayout = createPipelineLayout(device, stack, this.initSetLayout, 0);
			this.initPipeline = createComputePipeline(device, stack, this.initPipelineLayout, this.initShaderModule);

			// Pass 3 (jfa): 0=UBO, 1=jfaSeedIn, 2=jfaBarrier, 3=jfaSeedOut; 4B push constant
			VkDescriptorSetLayoutBinding.Buffer jfaBindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
			bind(jfaBindings, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
			bind(jfaBindings, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(jfaBindings, 2, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(jfaBindings, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
			this.jfaSetLayout = createSetLayout(device, stack, jfaBindings);
			this.jfaPipelineLayout = createPipelineLayout(device, stack, this.jfaSetLayout, PUSH_INT_SIZE);
			this.jfaPipeline = createComputePipeline(device, stack, this.jfaPipelineLayout, this.jfaShaderModule);

			// Pass 4 (composite + temporal fade + HUD): 0=UBO, 1=cleanWorld, 2=jfaSeedFinal, 3=prevTemp, 4=hud,
			// 5=currTemp, 6=output, 7=targetDepth, 8=histTargetDepth
			VkDescriptorSetLayoutBinding.Buffer compBindings = VkDescriptorSetLayoutBinding.calloc(9, stack);
			bind(compBindings, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
			bind(compBindings, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(compBindings, 2, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(compBindings, 3, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(compBindings, 4, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			bind(compBindings, 5, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
			bind(compBindings, 6, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
			bind(compBindings, 7, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
			bind(compBindings, 8, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
			this.compositeSetLayout = createSetLayout(device, stack, compBindings);
			this.compositePipelineLayout = createPipelineLayout(device, stack, this.compositeSetLayout, 0);
			this.compositePipeline =
					createComputePipeline(device, stack, this.compositePipelineLayout, this.compositeShaderModule);

			// Descriptor pool for 6 sets: splatCurr, splatHist, init, jfaAtoB, jfaBtoA, composite
			VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(4, stack);
			poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(6);
			poolSizes
					.get(1)
					.type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.descriptorCount(18);
			poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(6);
			poolSizes.get(3).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(8);

			VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
					.sType$Default()
					.maxSets(6)
					.pPoolSizes(poolSizes);
			LongBuffer pPool = stack.mallocLong(1);
			checkVk(VK10.vkCreateDescriptorPool(device.vkDevice(), poolInfo, null, pPool), "vkCreateDescriptorPool");
			this.descriptorPool = pPool.get(0);

			VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack)
					.sType$Default()
					.descriptorPool(this.descriptorPool)
					.pSetLayouts(stack.longs(
							this.splatSetLayout,
							this.splatSetLayout,
							this.initSetLayout,
							this.jfaSetLayout,
							this.jfaSetLayout,
							this.compositeSetLayout));
			LongBuffer pSets = stack.mallocLong(6);
			checkVk(VK10.vkAllocateDescriptorSets(device.vkDevice(), allocInfo, pSets), "vkAllocateDescriptorSets");
			this.splatCurrSet = pSets.get(0);
			this.splatHistSet = pSets.get(1);
			this.initSet = pSets.get(2);
			this.jfaAtoBSet = pSets.get(3);
			this.jfaBtoASet = pSets.get(4);
			this.compositeSet = pSets.get(5);

			createUboBuffer(device, stack);
		}
	}

	private void ensureTransientResources(VulkanDevice device, int outputWidth, int outputHeight) {
		if (this.targetDepthBuffer != 0L
				&& this.allocatedOutputWidth == outputWidth
				&& this.allocatedOutputHeight == outputHeight) {
			return;
		}
		destroyTransientResources(device);

		int halfW = Math.max(1, (outputWidth + 1) / 2);
		int halfH = Math.max(1, (outputHeight + 1) / 2);
		long sizeBytes = (long) outputWidth * (long) outputHeight * 4L;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			long[] td = createDeviceBuffer(
					device,
					stack,
					sizeBytes,
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
					"targetDepth");
			this.targetDepthBuffer = td[0];
			this.targetDepthAllocation = td[1];

			long[] htd = createDeviceBuffer(
					device,
					stack,
					sizeBytes,
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
					"histTargetDepth");
			this.histTargetDepthBuffer = htd[0];
			this.histTargetDepthAllocation = htd[1];
			this.depthSsboSizeBytes = sizeBytes;

			int imgUsage = VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
			long[] cw = createTransientImage(
					device, stack, outputWidth, outputHeight, VK10.VK_FORMAT_R8G8B8A8_UNORM, imgUsage, "cleanWorld");
			this.cleanWorldImage = cw[0];
			this.cleanWorldAllocation = cw[1];
			this.cleanWorldView = cw[2];

			long[] ja =
					createTransientImage(device, stack, halfW, halfH, VK10.VK_FORMAT_R32G32_UINT, imgUsage, "jfaSeedA");
			this.jfaSeedAImage = ja[0];
			this.jfaSeedAAllocation = ja[1];
			this.jfaSeedAView = ja[2];

			long[] jb =
					createTransientImage(device, stack, halfW, halfH, VK10.VK_FORMAT_R32G32_UINT, imgUsage, "jfaSeedB");
			this.jfaSeedBImage = jb[0];
			this.jfaSeedBAllocation = jb[1];
			this.jfaSeedBView = jb[2];

			long[] bar = createTransientImage(
					device, stack, halfW, halfH, VK10.VK_FORMAT_R32_SFLOAT, imgUsage, "jfaBarrier");
			this.jfaBarrierImage = bar[0];
			this.jfaBarrierAllocation = bar[1];
			this.jfaBarrierView = bar[2];

			long[] tA = createTransientImage(
					device,
					stack,
					outputWidth,
					outputHeight,
					VK10.VK_FORMAT_R8G8B8A8_UNORM,
					imgUsage,
					"temporalStateA");
			this.temporalStateAImage = tA[0];
			this.temporalStateAAllocation = tA[1];
			this.temporalStateAView = tA[2];

			long[] tB = createTransientImage(
					device,
					stack,
					outputWidth,
					outputHeight,
					VK10.VK_FORMAT_R8G8B8A8_UNORM,
					imgUsage,
					"temporalStateB");
			this.temporalStateBImage = tB[0];
			this.temporalStateBAllocation = tB[1];
			this.temporalStateBView = tB[2];

			this.allocatedOutputWidth = outputWidth;
			this.allocatedOutputHeight = outputHeight;
			this.allocatedHalfWidth = halfW;
			this.allocatedHalfHeight = halfH;
			this.transientImagesNeedInit = true;
			this.hasTemporalHistory = false;
			this.temporalWriteB = false;
		}
	}

	public void recordDispatchRaw(
			VulkanDevice device,
			VkCommandBuffer cmdBuf,
			FrameMailbox.Slot currentSlot,
			FrameMailbox.Slot historySlot,
			long outputView,
			CameraPose renderPose,
			CameraPose presentPose,
			int extraFlags) {
		if (!isInitialized()
				|| currentSlot == null
				|| currentSlot.worldImageView == 0L
				|| currentSlot.worldDepthImageView == 0L
				|| currentSlot.handMaskImageView == 0L
				|| currentSlot.hudImageView == 0L
				|| outputView == 0L
				|| renderPose == null
				|| presentPose == null
				|| !renderPose.has6DofMatrices()) {
			return;
		}

		int worldWidth = currentSlot.worldWidth;
		int worldHeight = currentSlot.worldHeight;
		int outputWidth = currentSlot.width;
		int outputHeight = currentSlot.height;
		if (worldWidth <= 0 || worldHeight <= 0 || outputWidth <= 0 || outputHeight <= 0) {
			return;
		}

		ensureTransientResources(device, outputWidth, outputHeight);

		boolean hasHistory = historySlot != null
				&& historySlot.renderPose != null
				&& historySlot.renderPose.has6DofMatrices()
				&& historySlot.hasDepth
				&& historySlot.worldImageView != 0L
				&& historySlot.worldDepthImageView != 0L
				&& historySlot.handMaskImageView != 0L
				&& historySlot.worldWidth > 0
				&& historySlot.worldHeight > 0;

		Matrix4fc srcProj = renderPose.projMatrix();
		CameraPose.computePreservedTargetViewRotation(
				renderPose, presentPose, this.srcViewRotScratch, this.dstViewRotScratch);
		float fovZoom = computeFovZoomScale(renderPose, presentPose);
		CameraPose.computeNominalProjection(
				srcProj,
				currentSlot.overscanScaleX * fovZoom,
				currentSlot.overscanScaleY * fovZoom,
				this.dstProjScratch);
		applyRelativeCameraEffects(
				renderPose, presentPose, this.srcViewRotScratch, this.dstViewRotScratch, this.dstProjScratch);

		srcProj.mul(this.srcViewRotScratch, this.srcViewProjScratch);
		this.srcViewProjScratch.invert(this.srcInvViewProjScratch);
		this.dstProjScratch.mul(this.dstViewRotScratch, this.dstViewProjScratch);
		this.dstViewProjScratch.invert(this.dstInvViewProjScratch);
		CameraPose.computeRelativeTranslation(renderPose, presentPose, this.deltaPosScratch);
		float transDist = this.deltaPosScratch.length();
		// Skip the second full-res history depth splat when translation is very small (3-round JFA handles narrow
		// holes).
		if (transDist < HISTORY_SPLAT_MIN_DIST) {
			hasHistory = false;
		}

		if (hasHistory) {
			CameraPose histPose = historySlot.renderPose;
			histPose.computeWorldViewRotationMatrix(this.histViewRotScratch);
			histPose.projMatrix().mul(this.histViewRotScratch, this.histViewProjScratch);
			this.histViewProjScratch.invert(this.histInvViewProjScratch);
			CameraPose.computeRelativeTranslation(histPose, presentPose, this.histDeltaPosScratch);
		} else {
			this.histViewProjScratch.set(this.srcViewProjScratch);
			this.histInvViewProjScratch.set(this.srcInvViewProjScratch);
			this.histDeltaPosScratch.set(this.deltaPosScratch);
		}

		long nowNanos = System.nanoTime();
		boolean epochReset = !this.hasTemporalHistory || (currentSlot.continuityEpoch != this.lastContinuityEpoch);
		boolean frameChanged = !epochReset && (currentSlot.sequence != this.lastWorldSequence);
		float dtMs = (this.lastDispatchNanos > 0L)
				? Math.max(1.0f, Math.min(50.0f, (nowNanos - this.lastDispatchNanos) * 1.0e-6f))
				: 8.0f;
		float fadeStep = Math.max(0.05f, Math.min(1.0f, dtMs / TEMPORAL_FADE_DURATION_MS));
		this.lastDispatchNanos = nowNanos;
		this.lastWorldSequence = currentSlot.sequence;
		this.lastContinuityEpoch = currentSlot.continuityEpoch;

		long prevTemporalView = this.temporalWriteB ? this.temporalStateAView : this.temporalStateBView;
		long currTemporalView = this.temporalWriteB ? this.temporalStateBView : this.temporalStateAView;
		this.temporalWriteB = !this.temporalWriteB;
		this.hasTemporalHistory = true;

		int flags = (currentSlot.hasHud ? FLAG_HUD_OVERLAY : 0)
				| (currentSlot.hasHandMask ? FLAG_HAND_MASK : 0)
				| (DEBUG_HOLES ? FLAG_DEBUG_HOLES : 0)
				| (hasHistory ? FLAG_HAS_HISTORY : 0)
				| (hasHistory && historySlot.hasHandMask ? FLAG_HIST_HAND_MASK : 0)
				| extraFlags;

		int histW = hasHistory ? historySlot.worldWidth : worldWidth;
		int histH = hasHistory ? historySlot.worldHeight : worldHeight;

		ByteBuffer uboBuf = MemoryUtil.memByteBuffer(this.uboMappedAddress, UBO_SIZE);
		this.srcViewProjScratch.get(0, uboBuf);
		this.srcInvViewProjScratch.get(64, uboBuf);
		this.dstViewProjScratch.get(128, uboBuf);
		this.dstInvViewProjScratch.get(192, uboBuf);
		this.histViewProjScratch.get(256, uboBuf);
		this.histInvViewProjScratch.get(320, uboBuf);
		uboBuf.putFloat(384, this.deltaPosScratch.x);
		uboBuf.putFloat(388, this.deltaPosScratch.y);
		uboBuf.putFloat(392, this.deltaPosScratch.z);
		uboBuf.putFloat(396, 0.0f);
		uboBuf.putFloat(400, this.histDeltaPosScratch.x);
		uboBuf.putFloat(404, this.histDeltaPosScratch.y);
		uboBuf.putFloat(408, this.histDeltaPosScratch.z);
		uboBuf.putFloat(412, 0.0f);
		uboBuf.putInt(416, worldWidth);
		uboBuf.putInt(420, worldHeight);
		uboBuf.putInt(424, outputWidth);
		uboBuf.putInt(428, outputHeight);
		uboBuf.putInt(432, currentSlot.cropOffsetX);
		uboBuf.putInt(436, currentSlot.cropOffsetY);
		uboBuf.putInt(440, flags);
		uboBuf.putInt(444, 0);
		uboBuf.putFloat(448, currentSlot.overscanScaleX);
		uboBuf.putFloat(452, currentSlot.overscanScaleY);
		uboBuf.putFloat(456, SKY_DEPTH_EPS);
		uboBuf.putFloat(460, DEPTH_TOLERANCE);
		uboBuf.putInt(464, histW);
		uboBuf.putInt(468, histH);
		uboBuf.putInt(472, this.allocatedHalfWidth);
		uboBuf.putInt(476, this.allocatedHalfHeight);
		uboBuf.putFloat(480, fadeStep);
		uboBuf.putFloat(484, frameChanged ? 1.0f : 0.0f);
		uboBuf.putFloat(488, epochReset ? 1.0f : 0.0f);
		uboBuf.putFloat(492, 0.0f);
		Vma.vmaFlushAllocation(device.vma(), this.uboAllocation, 0L, UBO_SIZE);

		// Compute JFA step count from both rotation-induced hand shift and near-object translation parallax.
		// Each half-res JFA sequence (maxJfaStep..1) reaches (4 * maxJfaStep - 2) full-res pixels inward.
		// At 0.35m from a tree/wall, translation parallax is ~(transDist / 0.35) * (outputHeight * 0.5 / tanHalfFov).
		float dYaw = wrapAngleDeltaDeg(presentPose.yawDeg() - renderPose.yawDeg());
		float dPitch = presentPose.pitchDeg() - renderPose.pitchDeg();
		float rotRad = (float) Math.toRadians(Math.hypot(dYaw, dPitch));
		float tanHalfFov = (float) Math.tan(Math.toRadians(Math.max(30.0f, renderPose.fovYDeg())) * 0.5f);
		float focalPx = (tanHalfFov > 1.0e-4f) ? (outputHeight * 0.5f) / tanHalfFov : (outputHeight * 0.7f);
		float handShiftPx = rotRad * focalPx;
		float nearTransShiftPx = (transDist / 0.35f) * focalPx;
		float requiredReachPx = Math.max(handShiftPx, nearTransShiftPx) + 24.0f;
		int maxJfaStep = selectMaxJfaStep(requiredReachPx);
		int jfaRounds = Integer.numberOfTrailingZeros(maxJfaStep) + 1;
		long finalJfaSeedView = (jfaRounds % 2 == 0) ? this.jfaSeedAView : this.jfaSeedBView;

		long histColorView = hasHistory ? historySlot.worldImageView : currentSlot.worldImageView;
		long histDepthView = hasHistory ? historySlot.worldDepthImageView : currentSlot.worldDepthImageView;
		long histMaskView = hasHistory ? historySlot.handMaskImageView : currentSlot.handMaskImageView;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			if (this.transientImagesNeedInit) {
				VkImageMemoryBarrier.Buffer initBarriers = VkImageMemoryBarrier.calloc(6, stack);
				fillGeneralBarrier(initBarriers.get(0), this.cleanWorldImage);
				fillGeneralBarrier(initBarriers.get(1), this.jfaSeedAImage);
				fillGeneralBarrier(initBarriers.get(2), this.jfaSeedBImage);
				fillGeneralBarrier(initBarriers.get(3), this.jfaBarrierImage);
				fillGeneralBarrier(initBarriers.get(4), this.temporalStateAImage);
				fillGeneralBarrier(initBarriers.get(5), this.temporalStateBImage);
				VK10.vkCmdPipelineBarrier(
						cmdBuf,
						VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
						VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
						0,
						null,
						null,
						initBarriers);
				this.transientImagesNeedInit = false;
			}

			VkDescriptorBufferInfo.Buffer uboInfo = bufInfo(stack, this.uboBuffer, UBO_SIZE);
			VkDescriptorBufferInfo.Buffer tdInfo = bufInfo(stack, this.targetDepthBuffer, this.depthSsboSizeBytes);
			VkDescriptorBufferInfo.Buffer htdInfo = bufInfo(stack, this.histTargetDepthBuffer, this.depthSsboSizeBytes);

			VkDescriptorImageInfo.Buffer currColorInfo = imgInfo(stack, this.linearSampler, currentSlot.worldImageView);
			VkDescriptorImageInfo.Buffer currDepthInfo =
					imgInfo(stack, this.nearestSampler, currentSlot.worldDepthImageView);
			VkDescriptorImageInfo.Buffer currMaskInfo =
					imgInfo(stack, this.nearestSampler, currentSlot.handMaskImageView);
			VkDescriptorImageInfo.Buffer histColorInfo = imgInfo(stack, this.linearSampler, histColorView);
			VkDescriptorImageInfo.Buffer histDepthInfo = imgInfo(stack, this.nearestSampler, histDepthView);
			VkDescriptorImageInfo.Buffer histMaskInfo = imgInfo(stack, this.nearestSampler, histMaskView);
			VkDescriptorImageInfo.Buffer hudInfo = imgInfo(stack, this.nearestSampler, currentSlot.hudImageView);

			VkDescriptorImageInfo.Buffer cleanWriteInfo = imgInfo(stack, 0L, this.cleanWorldView);
			VkDescriptorImageInfo.Buffer cleanReadInfo = imgInfo(stack, this.nearestSampler, this.cleanWorldView);
			VkDescriptorImageInfo.Buffer seedAWriteInfo = imgInfo(stack, 0L, this.jfaSeedAView);
			VkDescriptorImageInfo.Buffer seedAReadInfo = imgInfo(stack, this.nearestSampler, this.jfaSeedAView);
			VkDescriptorImageInfo.Buffer seedBWriteInfo = imgInfo(stack, 0L, this.jfaSeedBView);
			VkDescriptorImageInfo.Buffer seedBReadInfo = imgInfo(stack, this.nearestSampler, this.jfaSeedBView);
			VkDescriptorImageInfo.Buffer barrierWriteInfo = imgInfo(stack, 0L, this.jfaBarrierView);
			VkDescriptorImageInfo.Buffer barrierReadInfo = imgInfo(stack, this.nearestSampler, this.jfaBarrierView);
			VkDescriptorImageInfo.Buffer finalSeedReadInfo = imgInfo(stack, this.nearestSampler, finalJfaSeedView);
			VkDescriptorImageInfo.Buffer prevTempReadInfo = imgInfo(stack, this.nearestSampler, prevTemporalView);
			VkDescriptorImageInfo.Buffer currTempWriteInfo = imgInfo(stack, 0L, currTemporalView);
			VkDescriptorImageInfo.Buffer outWriteInfo = imgInfo(stack, 0L, outputView);

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(38, stack);
			int w = 0;
			// splatCurrSet (4)
			writeBuf(writes.get(w++), this.splatCurrSet, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboInfo);
			writeImg(
					writes.get(w++),
					this.splatCurrSet,
					1,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					currDepthInfo);
			writeImg(
					writes.get(w++),
					this.splatCurrSet,
					2,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					currMaskInfo);
			writeBuf(writes.get(w++), this.splatCurrSet, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, tdInfo);

			// splatHistSet (4)
			writeBuf(writes.get(w++), this.splatHistSet, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboInfo);
			writeImg(
					writes.get(w++),
					this.splatHistSet,
					1,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					histDepthInfo);
			writeImg(
					writes.get(w++),
					this.splatHistSet,
					2,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					histMaskInfo);
			writeBuf(writes.get(w++), this.splatHistSet, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, htdInfo);

			// initSet (13)
			writeBuf(writes.get(w++), this.initSet, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboInfo);
			writeImg(writes.get(w++), this.initSet, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, currColorInfo);
			writeImg(writes.get(w++), this.initSet, 2, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, currDepthInfo);
			writeImg(writes.get(w++), this.initSet, 3, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, currMaskInfo);
			writeImg(writes.get(w++), this.initSet, 4, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, histColorInfo);
			writeImg(writes.get(w++), this.initSet, 5, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, histDepthInfo);
			writeImg(writes.get(w++), this.initSet, 6, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, histMaskInfo);
			writeBuf(writes.get(w++), this.initSet, 7, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, tdInfo);
			writeBuf(writes.get(w++), this.initSet, 8, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, htdInfo);
			writeImg(writes.get(w++), this.initSet, 9, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, cleanWriteInfo);
			writeImg(writes.get(w++), this.initSet, 10, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, seedAWriteInfo);
			writeImg(writes.get(w++), this.initSet, 11, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, seedBWriteInfo);
			writeImg(writes.get(w++), this.initSet, 12, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, barrierWriteInfo);

			// jfaAtoBSet (4)
			writeBuf(writes.get(w++), this.jfaAtoBSet, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboInfo);
			writeImg(
					writes.get(w++), this.jfaAtoBSet, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, seedAReadInfo);
			writeImg(
					writes.get(w++),
					this.jfaAtoBSet,
					2,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					barrierReadInfo);
			writeImg(writes.get(w++), this.jfaAtoBSet, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, seedBWriteInfo);

			// jfaBtoASet (4)
			writeBuf(writes.get(w++), this.jfaBtoASet, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboInfo);
			writeImg(
					writes.get(w++), this.jfaBtoASet, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, seedBReadInfo);
			writeImg(
					writes.get(w++),
					this.jfaBtoASet,
					2,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					barrierReadInfo);
			writeImg(writes.get(w++), this.jfaBtoASet, 3, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, seedAWriteInfo);

			// compositeSet (7): cleanWorld + jfaSeedFinal + prevTemporal + hud -> currTemporal & outputImage
			writeBuf(writes.get(w++), this.compositeSet, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboInfo);
			writeImg(
					writes.get(w++),
					this.compositeSet,
					1,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					cleanReadInfo);
			writeImg(
					writes.get(w++),
					this.compositeSet,
					2,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					finalSeedReadInfo);
			writeImg(
					writes.get(w++),
					this.compositeSet,
					3,
					VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
					prevTempReadInfo);
			writeImg(writes.get(w++), this.compositeSet, 4, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, hudInfo);
			writeImg(writes.get(w++), this.compositeSet, 5, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, currTempWriteInfo);
			writeImg(writes.get(w++), this.compositeSet, 6, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, outWriteInfo);
			writeBuf(writes.get(w++), this.compositeSet, 7, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, tdInfo);
			writeBuf(writes.get(w++), this.compositeSet, 8, VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, htdInfo);

			VK10.vkUpdateDescriptorSets(device.vkDevice(), writes, null);

			// Clear depth SSBOs
			VK10.vkCmdFillBuffer(cmdBuf, this.targetDepthBuffer, 0L, this.depthSsboSizeBytes, 0);
			if (hasHistory) {
				VK10.vkCmdFillBuffer(cmdBuf, this.histTargetDepthBuffer, 0L, this.depthSsboSizeBytes, 0);
			}
			recordBarrier(
					cmdBuf,
					stack,
					VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
					VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
					VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);

			ByteBuffer pushInt = stack.malloc(PUSH_INT_SIZE);
			int outGroupsX = (outputWidth + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
			int outGroupsY = (outputHeight + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;

			// Pass 1a: Current frame depth splat
			VK10.vkCmdBindPipeline(cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.splatPipeline);
			VK10.vkCmdBindDescriptorSets(
					cmdBuf,
					VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
					this.splatPipelineLayout,
					0,
					stack.longs(this.splatCurrSet),
					null);
			pushInt.putInt(0, 0).position(0).limit(PUSH_INT_SIZE);
			VK10.vkCmdPushConstants(cmdBuf, this.splatPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushInt);
			VK10.vkCmdDispatch(
					cmdBuf,
					(worldWidth + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE,
					(worldHeight + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE,
					1);

			// Pass 1b: Optional same-epoch history frame depth splat
			if (hasHistory) {
				VK10.vkCmdBindDescriptorSets(
						cmdBuf,
						VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
						this.splatPipelineLayout,
						0,
						stack.longs(this.splatHistSet),
						null);
				pushInt.putInt(0, 1).position(0).limit(PUSH_INT_SIZE);
				VK10.vkCmdPushConstants(cmdBuf, this.splatPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushInt);
				VK10.vkCmdDispatch(
						cmdBuf,
						(histW + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE,
						(histH + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE,
						1);
			}

			recordComputeToComputeBarrier(cmdBuf, stack);

			// Pass 2: Reverse warp (with RGSS) + history backfill + half-res JFA seed/barrier init
			VK10.vkCmdBindPipeline(cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.initPipeline);
			VK10.vkCmdBindDescriptorSets(
					cmdBuf,
					VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
					this.initPipelineLayout,
					0,
					stack.longs(this.initSet),
					null);
			VK10.vkCmdDispatch(cmdBuf, outGroupsX, outGroupsY, 1);

			recordComputeToComputeBarrier(cmdBuf, stack);

			// Pass 3: Half-res depth-barrier-aware JFA ping-pong
			int halfGroupsX = (this.allocatedHalfWidth + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
			int halfGroupsY = (this.allocatedHalfHeight + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE;
			VK10.vkCmdBindPipeline(cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.jfaPipeline);
			boolean readA = true;
			for (int step = maxJfaStep; step >= 1; step >>= 1) {
				long set = readA ? this.jfaAtoBSet : this.jfaBtoASet;
				VK10.vkCmdBindDescriptorSets(
						cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.jfaPipelineLayout, 0, stack.longs(set), null);
				pushInt.putInt(0, step).position(0).limit(PUSH_INT_SIZE);
				VK10.vkCmdPushConstants(cmdBuf, this.jfaPipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushInt);
				VK10.vkCmdDispatch(cmdBuf, halfGroupsX, halfGroupsY, 1);
				recordComputeToComputeBarrier(cmdBuf, stack);
				readA = !readA;
			}

			// Pass 4: Depth-isolated JFA lookup + temporal hole fade + HUD composite -> outputImage
			VK10.vkCmdBindPipeline(cmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, this.compositePipeline);
			VK10.vkCmdBindDescriptorSets(
					cmdBuf,
					VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
					this.compositePipelineLayout,
					0,
					stack.longs(this.compositeSet),
					null);
			VK10.vkCmdDispatch(cmdBuf, outGroupsX, outGroupsY, 1);

			recordBarrier(
					cmdBuf,
					stack,
					VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK10.VK_ACCESS_SHADER_WRITE_BIT,
					VK10.VK_ACCESS_TRANSFER_READ_BIT | VK10.VK_ACCESS_SHADER_READ_BIT);
		}
	}

	public void destroy(VulkanDevice device) {
		destroyTransientResources(device);
		if (device != null) {
			if (this.uboBuffer != 0L) {
				if (this.uboMappedAddress != 0L) {
					Vma.vmaUnmapMemory(device.vma(), this.uboAllocation);
				}
				Vma.vmaDestroyBuffer(device.vma(), this.uboBuffer, this.uboAllocation);
			}
			if (this.descriptorPool != 0L) {
				VK10.vkDestroyDescriptorPool(device.vkDevice(), this.descriptorPool, null);
			}
			destroyPipelineTriple(device, this.splatPipeline, this.splatPipelineLayout, this.splatSetLayout);
			destroyPipelineTriple(device, this.initPipeline, this.initPipelineLayout, this.initSetLayout);
			destroyPipelineTriple(device, this.jfaPipeline, this.jfaPipelineLayout, this.jfaSetLayout);
			destroyPipelineTriple(
					device, this.compositePipeline, this.compositePipelineLayout, this.compositeSetLayout);
			if (this.linearSampler != 0L) {
				VK10.vkDestroySampler(device.vkDevice(), this.linearSampler, null);
			}
			if (this.nearestSampler != 0L) {
				VK10.vkDestroySampler(device.vkDevice(), this.nearestSampler, null);
			}
			destroyShader(device, this.splatShaderModule);
			destroyShader(device, this.initShaderModule);
			destroyShader(device, this.jfaShaderModule);
			destroyShader(device, this.compositeShaderModule);
		}
		this.uboBuffer = 0L;
		this.uboAllocation = 0L;
		this.uboMappedAddress = 0L;
		this.descriptorPool = 0L;
		this.splatCurrSet = 0L;
		this.splatHistSet = 0L;
		this.initSet = 0L;
		this.jfaAtoBSet = 0L;
		this.jfaBtoASet = 0L;
		this.compositeSet = 0L;
		this.splatPipeline = 0L;
		this.splatPipelineLayout = 0L;
		this.splatSetLayout = 0L;
		this.initPipeline = 0L;
		this.initPipelineLayout = 0L;
		this.initSetLayout = 0L;
		this.jfaPipeline = 0L;
		this.jfaPipelineLayout = 0L;
		this.jfaSetLayout = 0L;
		this.compositePipeline = 0L;
		this.compositePipelineLayout = 0L;
		this.compositeSetLayout = 0L;
		this.linearSampler = 0L;
		this.nearestSampler = 0L;
		this.splatShaderModule = 0L;
		this.initShaderModule = 0L;
		this.jfaShaderModule = 0L;
		this.compositeShaderModule = 0L;
	}

	private void destroyTransientResources(VulkanDevice device) {
		if (device != null) {
			if (this.targetDepthBuffer != 0L) {
				Vma.vmaDestroyBuffer(device.vma(), this.targetDepthBuffer, this.targetDepthAllocation);
			}
			if (this.histTargetDepthBuffer != 0L) {
				Vma.vmaDestroyBuffer(device.vma(), this.histTargetDepthBuffer, this.histTargetDepthAllocation);
			}
			destroyImage(device, this.cleanWorldImage, this.cleanWorldAllocation, this.cleanWorldView);
			destroyImage(device, this.jfaSeedAImage, this.jfaSeedAAllocation, this.jfaSeedAView);
			destroyImage(device, this.jfaSeedBImage, this.jfaSeedBAllocation, this.jfaSeedBView);
			destroyImage(device, this.jfaBarrierImage, this.jfaBarrierAllocation, this.jfaBarrierView);
			destroyImage(device, this.temporalStateAImage, this.temporalStateAAllocation, this.temporalStateAView);
			destroyImage(device, this.temporalStateBImage, this.temporalStateBAllocation, this.temporalStateBView);
		}
		this.targetDepthBuffer = 0L;
		this.targetDepthAllocation = 0L;
		this.histTargetDepthBuffer = 0L;
		this.histTargetDepthAllocation = 0L;
		this.depthSsboSizeBytes = 0L;
		this.cleanWorldImage = 0L;
		this.cleanWorldAllocation = 0L;
		this.cleanWorldView = 0L;
		this.jfaSeedAImage = 0L;
		this.jfaSeedAAllocation = 0L;
		this.jfaSeedAView = 0L;
		this.jfaSeedBImage = 0L;
		this.jfaSeedBAllocation = 0L;
		this.jfaSeedBView = 0L;
		this.jfaBarrierImage = 0L;
		this.jfaBarrierAllocation = 0L;
		this.jfaBarrierView = 0L;
		this.temporalStateAImage = 0L;
		this.temporalStateAAllocation = 0L;
		this.temporalStateAView = 0L;
		this.temporalStateBImage = 0L;
		this.temporalStateBAllocation = 0L;
		this.temporalStateBView = 0L;
		this.allocatedOutputWidth = 0;
		this.allocatedOutputHeight = 0;
		this.allocatedHalfWidth = 0;
		this.allocatedHalfHeight = 0;
		this.transientImagesNeedInit = false;
		this.hasTemporalHistory = false;
		this.temporalWriteB = false;
		this.lastWorldSequence = -1L;
		this.lastContinuityEpoch = -1L;
		this.lastDispatchNanos = 0L;
	}

	private void createUboBuffer(VulkanDevice device, MemoryStack stack) {
		VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(UBO_SIZE)
				.usage(VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
		VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
				.usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST)
				.flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
						| Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
		LongBuffer pBuf = stack.mallocLong(1);
		PointerBuffer pAlloc = stack.mallocPointer(1);
		checkVk(Vma.vmaCreateBuffer(device.vma(), bufInfo, allocInfo, pBuf, pAlloc, null), "vmaCreateBuffer(ubo)");
		this.uboBuffer = pBuf.get(0);
		this.uboAllocation = pAlloc.get(0);
		PointerBuffer pMapped = stack.mallocPointer(1);
		checkVk(Vma.vmaMapMemory(device.vma(), this.uboAllocation, pMapped), "vmaMapMemory(ubo)");
		this.uboMappedAddress = pMapped.get(0);
	}

	private static long[] createDeviceBuffer(
			VulkanDevice device, MemoryStack stack, long sizeBytes, int usage, String label) {
		VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(sizeBytes)
				.usage(usage)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
		VmaAllocationCreateInfo allocInfo =
				VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
		LongBuffer pBuf = stack.mallocLong(1);
		PointerBuffer pAlloc = stack.mallocPointer(1);
		checkVk(
				Vma.vmaCreateBuffer(device.vma(), bufInfo, allocInfo, pBuf, pAlloc, null),
				"vmaCreateBuffer(" + label + ")");
		return new long[] {pBuf.get(0), pAlloc.get(0)};
	}

	private static long[] createTransientImage(
			VulkanDevice device, MemoryStack stack, int width, int height, int vkFormat, int usage, String label) {
		VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack)
				.sType$Default()
				.imageType(VK10.VK_IMAGE_TYPE_2D)
				.format(vkFormat)
				.mipLevels(1)
				.arrayLayers(1)
				.samples(VK10.VK_SAMPLE_COUNT_1_BIT)
				.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
				.usage(usage)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
				.initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
		imageInfo.extent().width(width).height(height).depth(1);

		VmaAllocationCreateInfo allocInfo =
				VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
		LongBuffer pImg = stack.mallocLong(1);
		PointerBuffer pAlloc = stack.mallocPointer(1);
		checkVk(
				Vma.vmaCreateImage(device.vma(), imageInfo, allocInfo, pImg, pAlloc, null),
				"vmaCreateImage(" + label + ")");
		long img = pImg.get(0);
		long alloc = pAlloc.get(0);

		VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
				.sType$Default()
				.image(img)
				.viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
				.format(vkFormat);
		viewInfo.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
		LongBuffer pView = stack.mallocLong(1);
		checkVk(VK10.vkCreateImageView(device.vkDevice(), viewInfo, null, pView), "vkCreateImageView(" + label + ")");
		return new long[] {img, alloc, pView.get(0)};
	}

	private static void fillGeneralBarrier(VkImageMemoryBarrier barrier, long image) {
		barrier.sType$Default()
				.oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
				.newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
				.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
				.image(image)
				.srcAccessMask(0)
				.dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
		barrier.subresourceRange()
				.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
				.baseMipLevel(0)
				.levelCount(1)
				.baseArrayLayer(0)
				.layerCount(1);
	}

	private static void recordComputeToComputeBarrier(VkCommandBuffer cmdBuf, MemoryStack stack) {
		recordBarrier(
				cmdBuf,
				stack,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK10.VK_ACCESS_SHADER_WRITE_BIT,
				VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_SHADER_WRITE_BIT);
	}

	private static void recordBarrier(
			VkCommandBuffer cmdBuf, MemoryStack stack, int srcStage, int dstStage, int srcAccess, int dstAccess) {
		VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack)
				.sType$Default()
				.srcAccessMask(srcAccess)
				.dstAccessMask(dstAccess);
		VK10.vkCmdPipelineBarrier(cmdBuf, srcStage, dstStage, 0, barrier, null, null);
	}

	private static void bind(VkDescriptorSetLayoutBinding.Buffer buf, int idx, int type) {
		buf.get(idx).binding(idx).descriptorType(type).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
	}

	private static VkDescriptorBufferInfo.Buffer bufInfo(MemoryStack stack, long buffer, long range) {
		return VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer).offset(0L).range(range);
	}

	private static VkDescriptorImageInfo.Buffer imgInfo(MemoryStack stack, long sampler, long view) {
		return VkDescriptorImageInfo.calloc(1, stack)
				.sampler(sampler)
				.imageView(view)
				.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
	}

	private static void writeBuf(
			VkWriteDescriptorSet write, long set, int binding, int type, VkDescriptorBufferInfo.Buffer info) {
		write.sType$Default()
				.dstSet(set)
				.dstBinding(binding)
				.descriptorType(type)
				.descriptorCount(1)
				.pBufferInfo(info);
	}

	private static void writeImg(
			VkWriteDescriptorSet write, long set, int binding, int type, VkDescriptorImageInfo.Buffer info) {
		write.sType$Default()
				.dstSet(set)
				.dstBinding(binding)
				.descriptorType(type)
				.descriptorCount(1)
				.pImageInfo(info);
	}

	private static void destroyPipelineTriple(VulkanDevice device, long pipeline, long layout, long setLayout) {
		if (pipeline != 0L) {
			VK10.vkDestroyPipeline(device.vkDevice(), pipeline, null);
		}
		if (layout != 0L) {
			VK10.vkDestroyPipelineLayout(device.vkDevice(), layout, null);
		}
		if (setLayout != 0L) {
			VK10.vkDestroyDescriptorSetLayout(device.vkDevice(), setLayout, null);
		}
	}

	private static void destroyShader(VulkanDevice device, long module) {
		if (module != 0L) {
			VK10.vkDestroyShaderModule(device.vkDevice(), module, null);
		}
	}

	private static void destroyImage(VulkanDevice device, long image, long alloc, long view) {
		if (view != 0L) {
			VK10.vkDestroyImageView(device.vkDevice(), view, null);
		}
		if (image != 0L) {
			Vma.vmaDestroyImage(device.vma(), image, alloc);
		}
	}

	private static long createShaderModule(VulkanDevice device, MemoryStack stack, byte[] spirv) {
		ByteBuffer codeBuf = MemoryUtil.memAlloc(spirv.length);
		try {
			codeBuf.put(spirv).flip();
			VkShaderModuleCreateInfo moduleInfo =
					VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(codeBuf);
			LongBuffer pModule = stack.mallocLong(1);
			checkVk(VK10.vkCreateShaderModule(device.vkDevice(), moduleInfo, null, pModule), "vkCreateShaderModule");
			return pModule.get(0);
		} finally {
			MemoryUtil.memFree(codeBuf);
		}
	}

	private static long createSampler(VulkanDevice device, MemoryStack stack, int filter) {
		VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
				.sType$Default()
				.magFilter(filter)
				.minFilter(filter)
				.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.maxLod(1.0f);
		LongBuffer pSampler = stack.mallocLong(1);
		checkVk(VK10.vkCreateSampler(device.vkDevice(), samplerInfo, null, pSampler), "vkCreateSampler");
		return pSampler.get(0);
	}

	private static long createSetLayout(
			VulkanDevice device, MemoryStack stack, VkDescriptorSetLayoutBinding.Buffer bindings) {
		VkDescriptorSetLayoutCreateInfo setLayoutInfo =
				VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
		LongBuffer pSetLayout = stack.mallocLong(1);
		checkVk(
				VK10.vkCreateDescriptorSetLayout(device.vkDevice(), setLayoutInfo, null, pSetLayout),
				"vkCreateDescriptorSetLayout");
		return pSetLayout.get(0);
	}

	private static long createPipelineLayout(VulkanDevice device, MemoryStack stack, long setLayout, int pushSize) {
		VkPipelineLayoutCreateInfo layoutInfo =
				VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout));
		if (pushSize > 0) {
			VkPushConstantRange.Buffer pushRange = VkPushConstantRange.calloc(1, stack)
					.stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
					.offset(0)
					.size(pushSize);
			layoutInfo.pPushConstantRanges(pushRange);
		}
		LongBuffer pLayout = stack.mallocLong(1);
		checkVk(VK10.vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, pLayout), "vkCreatePipelineLayout");
		return pLayout.get(0);
	}

	private static long createComputePipeline(
			VulkanDevice device, MemoryStack stack, long pipelineLayout, long shaderModule) {
		VkComputePipelineCreateInfo.Buffer pipeInfo =
				VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(pipelineLayout);
		pipeInfo.stage()
				.sType$Default()
				.stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
				.module(shaderModule)
				.pName(stack.UTF8("main"));
		LongBuffer pPipeline = stack.mallocLong(1);
		checkVk(
				VK10.vkCreateComputePipelines(device.vkDevice(), VK10.VK_NULL_HANDLE, pipeInfo, null, pPipeline),
				"vkCreateComputePipelines");
		return pPipeline.get(0);
	}

	/**
	 * Replaces the world frame's {@code bobHurt}/{@code bobView}/{@code nausea}/{@code portal}
	 * matrices with the 180Hz interpolated target effects. Automatically handles both Vanilla
	 * (where bob is baked into {@code srcProj}) and Iris (where bob is baked into {@code srcViewRot}).
	 */
	private static void applyRelativeCameraEffects(
			CameraPose renderPose, CameraPose presentPose, Matrix4f srcViewRot, Matrix4f dstViewRot, Matrix4f dstProj) {
		CameraEffects srcFx = renderPose.effects();
		CameraEffects dstFx = presentPose.effects();
		if (!srcFx.isActive() && !dstFx.isActive()) {
			return;
		}
		// Detect whether srcViewRot already carries a local view-space transform (Iris bobView/bobHurt).
		Matrix4f srcEulerT =
				renderPose.computeEulerWorldViewRotationMatrix(new Matrix4f()).transpose();
		Matrix4f viewLocal = srcViewRot.mul(srcEulerT, new Matrix4f());
		boolean bobInView = !isApproximatelyIdentity(viewLocal);

		if (bobInView) {
			// Iris path: bob lives in viewRot, nausea/portal distortion lives in proj.
			Matrix4f srcBobInv = srcFx.computeBobMatrix(true, new Matrix4f()).invert();
			Matrix4f dstBob = dstFx.computeBobMatrix(true, new Matrix4f());
			Matrix4f deltaBob = dstBob.mul(srcBobInv, new Matrix4f());
			deltaBob.mul(dstViewRot, dstViewRot);

			if (srcFx.distortionStrength() > 1.0e-5f || dstFx.distortionStrength() > 1.0e-5f) {
				Matrix4f srcDistInv =
						srcFx.computeDistortionMatrix(new Matrix4f()).invert();
				Matrix4f dstDist = dstFx.computeDistortionMatrix(new Matrix4f());
				dstProj.mul(srcDistInv).mul(dstDist);
			}
		} else {
			// Vanilla path: bobHurt * bobView * nausea are all right-multiplied into proj.
			Matrix4f srcCombinedInv =
					srcFx.computeCombinedMatrix(true, new Matrix4f()).invert();
			Matrix4f dstCombined = dstFx.computeCombinedMatrix(true, new Matrix4f());
			dstProj.mul(srcCombinedInv).mul(dstCombined);
		}
	}

	private static boolean isApproximatelyIdentity(Matrix4f m) {
		float err = Math.abs(m.m00() - 1.0f)
				+ Math.abs(m.m11() - 1.0f)
				+ Math.abs(m.m22() - 1.0f)
				+ Math.abs(m.m01())
				+ Math.abs(m.m02())
				+ Math.abs(m.m10())
				+ Math.abs(m.m12())
				+ Math.abs(m.m20())
				+ Math.abs(m.m21())
				+ Math.abs(m.m30())
				+ Math.abs(m.m31())
				+ Math.abs(m.m32());
		return err < 1.0e-4f;
	}

	private static float computeFovZoomScale(CameraPose renderPose, CameraPose presentPose) {
		float srcTan = renderPose.tanHalfFovY();
		float dstTan = presentPose.tanHalfFovY();
		if (srcTan <= 1.0e-4f || dstTan <= 1.0e-4f) {
			return 1.0f;
		}
		return Math.max(0.5f, Math.min(2.0f, srcTan / dstTan));
	}

	private static float wrapAngleDeltaDeg(float deltaDeg) {
		float wrapped = deltaDeg % 360.0f;
		if (wrapped > 180.0f) {
			wrapped -= 360.0f;
		} else if (wrapped < -180.0f) {
			wrapped += 360.0f;
		}
		return wrapped;
	}

	private static int selectMaxJfaStep(float requiredReachPx) {
		if (requiredReachPx <= 14.0f) {
			return 4;
		}
		if (requiredReachPx <= 30.0f) {
			return 8;
		}
		if (requiredReachPx <= 62.0f) {
			return 16;
		}
		if (requiredReachPx <= 126.0f) {
			return 32;
		}
		if (requiredReachPx <= 254.0f) {
			return 64;
		}
		return 128;
	}

	private static void checkVk(int result, String call) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(call + " failed: VkResult=" + result);
		}
	}
}
