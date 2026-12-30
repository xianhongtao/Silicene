package xianhongtao.silicene.fabric;

import net.fabricmc.loader.api.FabricLoader;
import xianhongtao.silicene.platform.PlatformBridge;

import java.nio.file.Path;

public final class FabricPlatformBridge implements PlatformBridge {
	@Override
	public Path getConfigDir() {
		return FabricLoader.getInstance().getConfigDir();
	}

	@Override
	public boolean isModLoaded(String modId) {
		return FabricLoader.getInstance().isModLoaded(modId);
	}
}
