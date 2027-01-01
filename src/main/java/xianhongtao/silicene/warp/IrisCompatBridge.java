package xianhongtao.silicene.warp;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.targets.RenderTargets;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.vulkan.RenderPearlBridge;

import java.lang.reflect.Field;
import java.util.Optional;

public final class IrisCompatBridge {
	private boolean baselineInitialized;
	private int lastReloadVersion;
	private boolean lastShaderPackInUse;

	public boolean isIrisLoaded() {
		return Silicene.getPlatform() != null && Silicene.getPlatform().isModLoaded("iris");
	}

	public boolean pollShaderReloaded() {
		if (!isIrisLoaded()) {
			return false;
		}
		int version = IrisRuntime.getReloadVersion();
		boolean inUse = IrisRuntime.isShaderPackInUse();
		if (!this.baselineInitialized) {
			this.baselineInitialized = true;
			this.lastReloadVersion = version;
			this.lastShaderPackInUse = inUse;
			return false;
		}
		if (version != this.lastReloadVersion || inUse != this.lastShaderPackInUse) {
			this.lastReloadVersion = version;
			this.lastShaderPackInUse = inUse;
			return true;
		}
		return false;
	}

	public boolean isShaderPackInUse() {
		return isIrisLoaded() && IrisRuntime.isShaderPackInUse();
	}

	public Optional<DepthViews> getHandDepthViews() {
		if (!isIrisLoaded()) {
			return Optional.empty();
		}
		return IrisRuntime.getHandDepthViews();
	}

	public void resetTracking() {
		this.baselineInitialized = false;
	}

	public record DepthViews(long depthTex1View, long depthTex2View, int width, int height) {}

	private static final class IrisRuntime {
		private static final Field RENDER_TARGETS_FIELD = lookupRenderTargetsField();
		private static boolean loggedFieldError;

		private static Field lookupRenderTargetsField() {
			try {
				Field field = IrisRenderingPipeline.class.getDeclaredField("renderTargets");
				field.setAccessible(true);
				return field;
			} catch (NoSuchFieldException | SecurityException e) {
				Silicene.LOGGER.warn("Failed to locate IrisRenderingPipeline.renderTargets; hand mask disabled.", e);
				return null;
			}
		}

		private static int getReloadVersion() {
			return Iris.getPipelineManager().getVersionCounterForSodiumShaderReload();
		}

		private static boolean isShaderPackInUse() {
			return IrisApi.getInstance().isShaderPackInUse();
		}

		private static Optional<DepthViews> getHandDepthViews() {
			if (RENDER_TARGETS_FIELD == null) {
				return Optional.empty();
			}
			WorldRenderingPipeline pipeline = Iris.getPipelineManager().getPipelineNullable();
			if (!(pipeline instanceof IrisRenderingPipeline irisPipeline)) {
				return Optional.empty();
			}
			try {
				Object raw = RENDER_TARGETS_FIELD.get(irisPipeline);
				if (!(raw instanceof RenderTargets renderTargets)) {
					return Optional.empty();
				}
				GpuTextureView depth1 = renderTargets.getDepthTextureView(1);
				GpuTextureView depth2 = renderTargets.getDepthTextureView(2);
				if (depth1 == null || depth2 == null) {
					return Optional.empty();
				}
				long view1 = RenderPearlBridge.getVkImageView(depth1);
				long view2 = RenderPearlBridge.getVkImageView(depth2);
				int w1 = depth1.getWidth(0);
				int h1 = depth1.getHeight(0);
				int w2 = depth2.getWidth(0);
				int h2 = depth2.getHeight(0);
				if (view1 == 0L || view2 == 0L || w1 <= 0 || h1 <= 0 || w1 != w2 || h1 != h2) {
					return Optional.empty();
				}
				return Optional.of(new DepthViews(view1, view2, w1, h1));
			} catch (IllegalAccessException | RuntimeException e) {
				if (!loggedFieldError) {
					loggedFieldError = true;
					Silicene.LOGGER.warn("Failed to read Iris hand depth texture views.", e);
				}
				return Optional.empty();
			}
		}
	}
}
