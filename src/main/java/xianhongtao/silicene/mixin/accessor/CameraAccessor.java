package xianhongtao.silicene.mixin.accessor;

import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Camera.class)
public interface CameraAccessor {
	@Accessor("eyeHeight")
	float silicene$getEyeHeight();

	@Invoker("calculateFov")
	float silicene$calculateFov(float partialTick);
}
