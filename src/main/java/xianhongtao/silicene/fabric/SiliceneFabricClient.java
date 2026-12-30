package xianhongtao.silicene.fabric;

import net.fabricmc.api.ClientModInitializer;
import xianhongtao.silicene.Silicene;

public final class SiliceneFabricClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		Silicene.init(new FabricPlatformBridge());
	}
}
