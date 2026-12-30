package xianhongtao.silicene;

import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xianhongtao.silicene.config.SiliceneConfig;
import xianhongtao.silicene.platform.PlatformBridge;

import java.util.Objects;

public final class Silicene {
	public static final String MOD_ID = "silicene";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final SiliceneConfig CONFIG = new SiliceneConfig();
	private static volatile PlatformBridge platform;

	private Silicene() {
	}

	public static void init(PlatformBridge platformBridge) {
		platform = Objects.requireNonNull(platformBridge, "platformBridge");
		CONFIG.load(platform.getConfigDir().resolve(MOD_ID + ".json"));
	}

	public static PlatformBridge getPlatform() {
		return platform;
	}

	public static SiliceneConfig getConfig() {
		return CONFIG;
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}
}
