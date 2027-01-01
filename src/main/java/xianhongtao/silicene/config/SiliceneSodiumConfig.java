package xianhongtao.silicene.config;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.ConfigState;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.option.ControlValueFormatter;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import xianhongtao.silicene.Silicene;

public final class SiliceneSodiumConfig implements ConfigEntryPoint {
	public static final Identifier ENABLED_ID = Silicene.id("enabled");
	public static final Identifier REPROJECTION_INTERPOLATION_ID = Silicene.id("reprojection_interpolation");
	public static final Identifier OUTPUT_FPS_ID = Silicene.id("output_fps");
	public static final Identifier HORIZONTAL_OVERSCAN_ID = Silicene.id("horizontal_overscan");
	public static final Identifier VERTICAL_OVERSCAN_ID = Silicene.id("vertical_overscan");
	public static final Identifier PREDICTION_STRENGTH_ID = Silicene.id("prediction_strength");

	private static final Identifier SODIUM_VSYNC_ID = Identifier.parse("sodium:general.vsync");

	private static final ControlValueFormatter OUTPUT_FPS_FORMATTER = value -> {
		if (value <= SiliceneConfig.AUTO_OUTPUT_FPS) {
			return Component.translatable("silicene.option.output_fps.auto");
		}
		if (value >= SiliceneConfig.UNLIMITED_OUTPUT_FPS) {
			return Component.translatable("silicene.option.output_fps.unlimited");
		}
		return Component.translatable("silicene.option.output_fps.fps", value);
	};

	private static final ControlValueFormatter OVERSCAN_FORMATTER = value -> value <= 0
			? Component.translatable("silicene.option.overscan.off")
			: Component.translatable("silicene.option.overscan.percent", value);

	private static final ControlValueFormatter PREDICTION_FORMATTER = value -> value <= 0
			? Component.translatable("silicene.option.prediction.off")
			: Component.translatable("silicene.option.prediction.percent", value);

	private static boolean isVsyncEnabled(ConfigState state) {
		try {
			return state.readBooleanOption(SODIUM_VSYNC_ID);
		} catch (IllegalArgumentException ignored) {
			// Mods such as Sodium Extra / Reese's Sodium Options may replace sodium:general.vsync
			// with a non-boolean option or omit it; fall back to live vanilla Options.enableVsync().
			Minecraft mc = Minecraft.getInstance();
			return mc != null
					&& mc.options != null
					&& Boolean.TRUE.equals(mc.options.enableVsync().get());
		}
	}

	private static Component buildOutputFpsTooltip(int value) {
		Minecraft mc = Minecraft.getInstance();
		boolean vsyncEnabled = mc != null
				&& mc.options != null
				&& Boolean.TRUE.equals(mc.options.enableVsync().get());
		if (vsyncEnabled) {
			return Component.translatable("silicene.option.output_fps.tooltip")
					.append("\n\n")
					.append(Component.translatable("silicene.option.output_fps.tooltip.vsync_locked")
							.withStyle(ChatFormatting.YELLOW));
		}
		return Component.translatable("silicene.option.output_fps.tooltip");
	}

	@Override
	public void registerConfigLate(ConfigBuilder builder) {
		SiliceneConfig config = Silicene.getConfig();
		StorageEventHandler saveHandler = config::save;

		builder.registerOwnModOptions()
				.setIcon(Silicene.id("icon.png"))
				.addPage(builder.createOptionPage()
						.setName(Component.translatable("silicene.config.page"))
						.addOptionGroup(builder.createOptionGroup()
								.setName(Component.translatable("silicene.config.group.general"))
								.addOption(builder.createBooleanOption(ENABLED_ID)
										.setName(Component.translatable("silicene.option.enabled"))
										.setTooltip(Component.translatable("silicene.option.enabled.tooltip"))
										.setDefaultValue(true)
										.setStorageHandler(saveHandler)
										.setBinding(config::setEnabled, config::isEnabled))
								.addOption(builder.createBooleanOption(REPROJECTION_INTERPOLATION_ID)
										.setName(Component.translatable("silicene.option.reprojection_interpolation"))
										.setTooltip(Component.translatable(
												"silicene.option.reprojection_interpolation.tooltip"))
										.setDefaultValue(true)
										.setEnabledProvider(state -> state.readBooleanOption(ENABLED_ID), ENABLED_ID)
										.setStorageHandler(saveHandler)
										.setBinding(
												config::setReprojectionInterpolation,
												config::isReprojectionInterpolation))
								.addOption(builder.createIntegerOption(OUTPUT_FPS_ID)
										.setName(Component.translatable("silicene.option.output_fps"))
										.setTooltip(SiliceneSodiumConfig::buildOutputFpsTooltip)
										.setRange(
												SiliceneConfig.AUTO_OUTPUT_FPS,
												SiliceneConfig.UNLIMITED_OUTPUT_FPS,
												SiliceneConfig.OUTPUT_FPS_STEP)
										.setValueFormatter(OUTPUT_FPS_FORMATTER)
										.setDefaultValue(SiliceneConfig.AUTO_OUTPUT_FPS)
										.setEnabledProvider(
												state -> state.readBooleanOption(ENABLED_ID)
														&& state.readBooleanOption(REPROJECTION_INTERPOLATION_ID)
														&& !isVsyncEnabled(state),
												ENABLED_ID,
												REPROJECTION_INTERPOLATION_ID,
												SODIUM_VSYNC_ID,
												ConfigState.UPDATE_ON_APPLY,
												ConfigState.UPDATE_ON_REBUILD)
										.setStorageHandler(saveHandler)
										.setBinding(config::setOutputFpsLimit, config::getOutputFpsLimit))
								.addOption(builder.createIntegerOption(HORIZONTAL_OVERSCAN_ID)
										.setName(Component.translatable("silicene.option.horizontal_overscan"))
										.setTooltip(
												Component.translatable("silicene.option.horizontal_overscan.tooltip"))
										.setRange(
												SiliceneConfig.MIN_OVERSCAN_PERCENT,
												SiliceneConfig.MAX_OVERSCAN_PERCENT,
												1)
										.setValueFormatter(OVERSCAN_FORMATTER)
										.setDefaultValue(SiliceneConfig.DEFAULT_OVERSCAN_PERCENT)
										.setEnabledProvider(state -> state.readBooleanOption(ENABLED_ID), ENABLED_ID)
										.setStorageHandler(saveHandler)
										.setBinding(
												config::setHorizontalOverscanPercent,
												config::getHorizontalOverscanPercent))
								.addOption(builder.createIntegerOption(VERTICAL_OVERSCAN_ID)
										.setName(Component.translatable("silicene.option.vertical_overscan"))
										.setTooltip(Component.translatable("silicene.option.vertical_overscan.tooltip"))
										.setRange(
												SiliceneConfig.MIN_OVERSCAN_PERCENT,
												SiliceneConfig.MAX_OVERSCAN_PERCENT,
												1)
										.setValueFormatter(OVERSCAN_FORMATTER)
										.setDefaultValue(SiliceneConfig.DEFAULT_OVERSCAN_PERCENT)
										.setEnabledProvider(state -> state.readBooleanOption(ENABLED_ID), ENABLED_ID)
										.setStorageHandler(saveHandler)
										.setBinding(
												config::setVerticalOverscanPercent, config::getVerticalOverscanPercent))
								.addOption(builder.createIntegerOption(PREDICTION_STRENGTH_ID)
										.setName(Component.translatable("silicene.option.prediction_strength"))
										.setTooltip(
												Component.translatable("silicene.option.prediction_strength.tooltip"))
										.setRange(
												SiliceneConfig.MIN_PREDICTION_PERCENT,
												SiliceneConfig.MAX_PREDICTION_PERCENT,
												SiliceneConfig.PREDICTION_STEP)
										.setValueFormatter(PREDICTION_FORMATTER)
										.setDefaultValue(SiliceneConfig.DEFAULT_PREDICTION_PERCENT)
										.setEnabledProvider(state -> state.readBooleanOption(ENABLED_ID), ENABLED_ID)
										.setStorageHandler(saveHandler)
										.setBinding(
												config::setPredictionStrengthPercent,
												config::getPredictionStrengthPercent))));
	}
}
