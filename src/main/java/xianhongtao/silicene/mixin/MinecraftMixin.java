package xianhongtao.silicene.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xianhongtao.silicene.Silicene;
import xianhongtao.silicene.state.ResetReason;

import java.util.function.BooleanSupplier;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
	@WrapOperation(
			method = "<init>",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lcom/mojang/renderpearl/api/device/GpuDevice;createSurface(JLjava/util/function/BooleanSupplier;Z)Lcom/mojang/renderpearl/api/device/GpuSurface;"))
	private GpuSurface silicene$selectBestSurface(
			GpuDevice device,
			long windowHandle,
			BooleanSupplier isMinimized,
			boolean preferDXGI,
			Operation<GpuSurface> original) {
		boolean useDxgi = preferDXGI;
		if (Boolean.getBoolean("silicene.forceVulkanWsi")) {
			useDxgi = false;
		} else if (device.getDeviceInfo().features().dxgiSurface()) {
			// Always prefer native D3D12/DXGI surface when supported so toggling Silicene ON
			// mid-session never stays stuck on slow Windows Vulkan WSI.
			useDxgi = true;
		}
		return original.call(device, windowHandle, isMinimized, useDxgi);
	}

	@Inject(method = "renderFrame", at = @At("HEAD"))
	private void silicene$beforeRenderFrame(boolean renderLevel, CallbackInfo ci) {
		Silicene.getController().onBeforeRenderFrame((Minecraft) (Object) this);
	}

	@WrapOperation(
			method = "renderFrame",
			at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V"))
	private void silicene$guardAcquireNextTexture(GpuSurface surface, Operation<Void> original) {
		if (!Silicene.getController().isSwapchainTakenOver()) {
			original.call(surface);
		}
	}

	@WrapOperation(
			method = "renderFrame",
			at =
					@At(
							value = "INVOKE",
							target =
									"Lcom/mojang/renderpearl/api/device/GpuSurface;blitFromTexture(Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"))
	private void silicene$guardBlitFromTexture(
			GpuSurface surface, CommandEncoder encoder, GpuTextureView texture, Operation<Void> original) {
		if (!Silicene.getController().isSwapchainTakenOver()) {
			GpuTextureView view = Silicene.getController().resolveSyncBlitTextureView(texture);
			original.call(surface, encoder, view);
		}
	}

	@WrapOperation(
			method = "renderFrame",
			at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V"))
	private void silicene$guardPresent(GpuSurface surface, Operation<Void> original) {
		if (!Silicene.getController().isSwapchainTakenOver()) {
			original.call(surface);
		}
	}

	@Inject(
			method = "renderFrame",
			at =
					@At(
							value = "INVOKE",
							target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V",
							shift = At.Shift.AFTER))
	private void silicene$afterEncoderSubmit(boolean renderLevel, CallbackInfo ci) {
		Silicene.getController().onAfterEncoderSubmit();
	}

	@Inject(method = "renderFrame", at = @At("TAIL"))
	private void silicene$afterRenderFramePresent(boolean renderLevel, CallbackInfo ci) {
		Silicene.getController().onAfterPresent((Minecraft) (Object) this);
	}

	@Inject(method = "setLevel", at = @At("HEAD"))
	private void silicene$onSetLevel(ClientLevel level, CallbackInfo ci) {
		Silicene.getPoseSampler().incrementContinuityEpoch();
		if (level == null) {
			Silicene.getLifecycle().requestReset(ResetReason.DISCONNECT);
		} else {
			Silicene.getLifecycle().onLevelAttached();
		}
	}

	@Inject(method = "tick", at = @At("TAIL"))
	private void silicene$onClientTick(CallbackInfo ci) {
		Silicene.getController().onClientTick((Minecraft) (Object) this);
	}

	@Inject(method = "setCameraEntity", at = @At("TAIL"))
	private void silicene$onSetCameraEntity(Entity entity, CallbackInfo ci) {
		Silicene.getController().onCameraEntityChanged();
	}

	@Inject(
			method = {
				"disconnectFromWorld",
				"disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V",
				"clearClientLevel"
			},
			at = @At("HEAD"))
	private void silicene$onDisconnect(CallbackInfo ci) {
		Silicene.getLifecycle().requestReset(ResetReason.DISCONNECT);
	}

	@Inject(method = "invalidateSurfaceConfiguration", at = @At("HEAD"))
	private void silicene$onInvalidateSurface(CallbackInfo ci) {
		Silicene.getLifecycle().requestReset(ResetReason.SWAPCHAIN_RECREATE);
	}

	@Inject(
			method = {"exitWorldAndClose", "close"},
			at = @At("HEAD"))
	private void silicene$onClose(CallbackInfo ci) {
		Silicene.getLifecycle().requestReset(ResetReason.SHUTDOWN);
	}
}
