package xianhongtao.silicene.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import xianhongtao.silicene.Silicene;

@Mixin(GuiRenderer.class)
public abstract class GuiRendererMixin {
	@ModifyVariable(method = "executeDrawRange", at = @At("HEAD"), argsOnly = true)
	private RenderTarget silicene$redirectGuiTarget(RenderTarget target) {
		return Silicene.getController().getGuiRenderTarget(target);
	}
}
