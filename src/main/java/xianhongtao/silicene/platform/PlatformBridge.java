package xianhongtao.silicene.platform;

import java.nio.file.Path;

public interface PlatformBridge {
	Path getConfigDir();

	boolean isModLoaded(String modId);
}
