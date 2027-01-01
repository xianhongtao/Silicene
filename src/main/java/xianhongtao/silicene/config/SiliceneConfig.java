package xianhongtao.silicene.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;
import xianhongtao.silicene.Silicene;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public final class SiliceneConfig {
	public static final int MIN_OVERSCAN_PERCENT = 0;
	public static final int MAX_OVERSCAN_PERCENT = 40;
	public static final int DEFAULT_OVERSCAN_PERCENT = 15;
	public static final int MIN_PREDICTION_PERCENT = 0;
	public static final int MAX_PREDICTION_PERCENT = 150;
	public static final int PREDICTION_STEP = 5;
	public static final int DEFAULT_PREDICTION_PERCENT = 100;
	public static final int AUTO_OUTPUT_FPS = 0;
	public static final int MAX_MANUAL_OUTPUT_FPS = 360;
	public static final int UNLIMITED_OUTPUT_FPS = 365;
	public static final int OUTPUT_FPS_STEP = 5;

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private final List<Consumer<SiliceneConfig>> changeListeners = new CopyOnWriteArrayList<>();

	private transient volatile Path configPath;

	private volatile Data data = new Data();

	public synchronized void load(Path path) {
		this.configPath = Objects.requireNonNull(path, "path");
		if (!Files.exists(path)) {
			this.data = new Data();
			saveInternal(false);
			notifyListeners();
			return;
		}

		try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
			Data parsed = GSON.fromJson(reader, Data.class);
			if (parsed == null) {
				Silicene.LOGGER.warn("Silicene config file {} was empty; falling back to defaults.", path);
				this.data = new Data();
			} else {
				parsed.clamp();
				this.data = parsed;
			}
		} catch (IOException | JsonParseException e) {
			Silicene.LOGGER.warn("Failed to read Silicene config file {}; falling back to defaults.", path, e);
			this.data = new Data();
		}

		notifyListeners();
	}

	public synchronized void save() {
		this.data.clamp();
		saveInternal(true);
	}

	private void saveInternal(boolean notify) {
		Path path = this.configPath;
		if (path != null) {
			try {
				Path parent = path.getParent();
				if (parent != null) {
					Files.createDirectories(parent);
				}
				try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
					GSON.toJson(this.data, writer);
				}
			} catch (IOException e) {
				Silicene.LOGGER.warn("Failed to write Silicene config file {}.", path, e);
			}
		}
		if (notify) {
			notifyListeners();
		}
	}

	private void notifyListeners() {
		for (Consumer<SiliceneConfig> listener : this.changeListeners) {
			listener.accept(this);
		}
	}

	public void addChangeListener(Consumer<SiliceneConfig> listener) {
		this.changeListeners.add(Objects.requireNonNull(listener, "listener"));
	}

	public void removeChangeListener(Consumer<SiliceneConfig> listener) {
		this.changeListeners.remove(listener);
	}

	public boolean isEnabled() {
		return this.data.enabled;
	}

	public void setEnabled(boolean enabled) {
		if (this.data.enabled != enabled) {
			this.data.enabled = enabled;
		}
	}

	public boolean isReprojectionInterpolation() {
		return this.data.reprojectionInterpolation;
	}

	public void setReprojectionInterpolation(boolean reprojectionInterpolation) {
		if (this.data.reprojectionInterpolation != reprojectionInterpolation) {
			this.data.reprojectionInterpolation = reprojectionInterpolation;
		}
	}

	public int getHorizontalOverscanPercent() {
		return this.data.horizontalOverscanPercent;
	}

	public void setHorizontalOverscanPercent(int horizontalOverscanPercent) {
		this.data.horizontalOverscanPercent = clampOverscan(horizontalOverscanPercent);
	}

	public int getVerticalOverscanPercent() {
		return this.data.verticalOverscanPercent;
	}

	public void setVerticalOverscanPercent(int verticalOverscanPercent) {
		this.data.verticalOverscanPercent = clampOverscan(verticalOverscanPercent);
	}

	public int getPredictionStrengthPercent() {
		return this.data.predictionStrengthPercent;
	}

	public void setPredictionStrengthPercent(int predictionStrengthPercent) {
		this.data.predictionStrengthPercent = clampPrediction(predictionStrengthPercent);
	}

	public int getOutputFpsLimit() {
		return this.data.outputFpsLimit;
	}

	public void setOutputFpsLimit(int outputFpsLimit) {
		this.data.outputFpsLimit = clampOutputFps(outputFpsLimit);
	}

	public Path getConfigPath() {
		return this.configPath;
	}

	public static int clampOverscan(int value) {
		return Math.max(MIN_OVERSCAN_PERCENT, Math.min(MAX_OVERSCAN_PERCENT, value));
	}

	public static int clampPrediction(int value) {
		return Math.max(MIN_PREDICTION_PERCENT, Math.min(MAX_PREDICTION_PERCENT, value));
	}

	public static int clampOutputFps(int value) {
		return Math.max(AUTO_OUTPUT_FPS, Math.min(UNLIMITED_OUTPUT_FPS, value));
	}

	private static final class Data {
		@SerializedName("enabled")
		boolean enabled = true;

		@SerializedName("reprojectionInterpolation")
		boolean reprojectionInterpolation = true;

		@SerializedName("horizontalOverscanPercent")
		int horizontalOverscanPercent = DEFAULT_OVERSCAN_PERCENT;

		@SerializedName("verticalOverscanPercent")
		int verticalOverscanPercent = DEFAULT_OVERSCAN_PERCENT;

		@SerializedName("predictionStrengthPercent")
		int predictionStrengthPercent = DEFAULT_PREDICTION_PERCENT;

		@SerializedName("outputFpsLimit")
		int outputFpsLimit = AUTO_OUTPUT_FPS;

		void clamp() {
			this.horizontalOverscanPercent = clampOverscan(this.horizontalOverscanPercent);
			this.verticalOverscanPercent = clampOverscan(this.verticalOverscanPercent);
			this.predictionStrengthPercent = clampPrediction(this.predictionStrengthPercent);
			this.outputFpsLimit = clampOutputFps(this.outputFpsLimit);
		}
	}
}
