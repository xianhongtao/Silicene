package xianhongtao.silicene;

import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.config.SiliceneConfig;
import xianhongtao.silicene.platform.PlatformBridge;
import xianhongtao.silicene.state.ReprojectionLifecycleManager;
import xianhongtao.silicene.warp.ReprojectionController;

import java.util.Objects;

public final class Silicene {
	public static final String MOD_ID = "silicene";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final SiliceneConfig CONFIG = new SiliceneConfig();
	private static final ReprojectionLifecycleManager LIFECYCLE = new ReprojectionLifecycleManager();
	private static final PoseSampler POSE_SAMPLER = new PoseSampler();
	private static final ReprojectionController CONTROLLER = new ReprojectionController(LIFECYCLE, POSE_SAMPLER);

	private static volatile PlatformBridge platform;

	static {
		LIFECYCLE.setDrainCallback(CONTROLLER::drainAndDestroy);
		CONFIG.addChangeListener(CONTROLLER::onConfigChanged);
	}

	private Silicene() {}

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

	public static ReprojectionLifecycleManager getLifecycle() {
		return LIFECYCLE;
	}

	public static PoseSampler getPoseSampler() {
		return POSE_SAMPLER;
	}

	public static ReprojectionController getController() {
		return CONTROLLER;
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}
}
