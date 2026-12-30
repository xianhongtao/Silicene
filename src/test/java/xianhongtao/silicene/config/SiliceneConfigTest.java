package xianhongtao.silicene.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SiliceneConfigTest {
	@TempDir
	Path tempDir;

	@Test
	void defaultValuesAreAppliedAndPersisted() {
		Path path = this.tempDir.resolve("silicene.json");
		SiliceneConfig config = new SiliceneConfig();
		config.load(path);

		assertTrue(Files.exists(path));
		assertTrue(config.isEnabled());
		assertTrue(config.isReprojectionInterpolation());
		assertEquals(0, config.getHorizontalOverscanPercent());
		assertEquals(0, config.getVerticalOverscanPercent());
	}

	@Test
	void saveAndLoadRoundTripPreservesValues() {
		Path path = this.tempDir.resolve("silicene.json");
		SiliceneConfig writer = new SiliceneConfig();
		writer.load(path);
		writer.setEnabled(false);
		writer.setReprojectionInterpolation(false);
		writer.setHorizontalOverscanPercent(15);
		writer.setVerticalOverscanPercent(25);
		writer.save();

		SiliceneConfig reader = new SiliceneConfig();
		reader.load(path);
		assertFalse(reader.isEnabled());
		assertFalse(reader.isReprojectionInterpolation());
		assertEquals(15, reader.getHorizontalOverscanPercent());
		assertEquals(25, reader.getVerticalOverscanPercent());
	}

	@Test
	void outOfRangeOverscanValuesAreClamped() throws Exception {
		Path path = this.tempDir.resolve("silicene.json");
		Files.writeString(path, """
				{
				  "enabled": true,
				  "reprojectionInterpolation": true,
				  "horizontalOverscanPercent": -5,
				  "verticalOverscanPercent": 99
				}
				""", StandardCharsets.UTF_8);

		SiliceneConfig config = new SiliceneConfig();
		config.load(path);

		assertEquals(0, config.getHorizontalOverscanPercent());
		assertEquals(40, config.getVerticalOverscanPercent());

		config.setHorizontalOverscanPercent(120);
		config.setVerticalOverscanPercent(-10);
		assertEquals(40, config.getHorizontalOverscanPercent());
		assertEquals(0, config.getVerticalOverscanPercent());
	}

	@Test
	void malformedJsonFallsBackToDefaults() throws Exception {
		Path path = this.tempDir.resolve("silicene.json");
		Files.writeString(path, "{not valid json", StandardCharsets.UTF_8);

		SiliceneConfig config = new SiliceneConfig();
		config.load(path);

		assertTrue(config.isEnabled());
		assertTrue(config.isReprojectionInterpolation());
		assertEquals(0, config.getHorizontalOverscanPercent());
		assertEquals(0, config.getVerticalOverscanPercent());
	}

	@Test
	void changeListenerFiresOnSave() {
		Path path = this.tempDir.resolve("silicene.json");
		SiliceneConfig config = new SiliceneConfig();
		AtomicInteger notifications = new AtomicInteger();
		config.addChangeListener(ignored -> notifications.incrementAndGet());

		config.load(path);
		int afterLoad = notifications.get();
		assertEquals(1, afterLoad);

		config.setHorizontalOverscanPercent(12);
		config.save();
		assertEquals(2, notifications.get());
	}
}
