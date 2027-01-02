package xianhongtao.silicene.camera;

import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_EventFilter;
import org.lwjgl.sdl.SDL_MouseMotionEvent;
import org.lwjgl.system.MemoryUtil;
import xianhongtao.silicene.Silicene;

/**
 * Non-intrusive SDL3 event-watch mouse motion listener.
 * Observes {@code SDL_EVENT_MOUSE_MOTION} directly as SDL3's background raw-input thread
 * pushes events, without replacing Win32 {@code RegisterRawInputDevices} or cancelling
 * {@code MouseHandler} callbacks.
 */
public final class SdlEventWatchMouseInput {
	@FunctionalInterface
	public interface AngleDeltaConsumer {
		void accept(float dYawDeg, float dPitchDeg);
	}

	private final Object pendingLock = new Object();

	private volatile boolean started;
	private volatile boolean active;
	private volatile float degreesPerCountX;
	private volatile float degreesPerCountY;
	private volatile AngleDeltaConsumer consumer;

	private SDL_EventFilter eventFilter;
	private double pendingGameDX;
	private double pendingGameDY;

	public synchronized void start(AngleDeltaConsumer consumer) {
		if (this.started) {
			return;
		}
		this.consumer = consumer;
		this.eventFilter = SDL_EventFilter.create(this::onSdlEvent);
		boolean added = SDLEvents.SDL_AddEventWatch(this.eventFilter, 0L);
		if (!added) {
			this.eventFilter.free();
			this.eventFilter = null;
			Silicene.LOGGER.warn("SDL_AddEventWatch failed; high-frequency SDL mouse watch unavailable.");
			return;
		}
		this.started = true;
		Silicene.LOGGER.info("Silicene SDL3 event-watch mouse listener started.");
	}

	public synchronized void stop() {
		this.active = false;
		clearPendingGameCounts();
		if (this.eventFilter != null) {
			if (this.started) {
				SDLEvents.SDL_RemoveEventWatch(this.eventFilter, 0L);
			}
			this.eventFilter.free();
			this.eventFilter = null;
		}
		this.started = false;
	}

	public boolean isStarted() {
		return this.started;
	}

	public boolean isActive() {
		return this.started && this.active;
	}

	public void setActive(boolean active, float degreesPerCountX, float degreesPerCountY) {
		this.degreesPerCountX = degreesPerCountX;
		this.degreesPerCountY = degreesPerCountY;
		this.active = active;
		if (!active) {
			clearPendingGameCounts();
		}
	}

	public void onMainThreadConsumedMovement(double dx, double dy) {
		synchronized (this.pendingLock) {
			this.pendingGameDX -= dx;
			this.pendingGameDY -= dy;
		}
	}

	public void getPendingAngleDeltas(float[] outYawPitch) {
		double dx;
		double dy;
		synchronized (this.pendingLock) {
			dx = this.pendingGameDX;
			dy = this.pendingGameDY;
		}
		outYawPitch[0] = (float) (dx * this.degreesPerCountX);
		outYawPitch[1] = (float) (dy * this.degreesPerCountY);
	}

	public void clearPendingGameCounts() {
		synchronized (this.pendingLock) {
			this.pendingGameDX = 0.0;
			this.pendingGameDY = 0.0;
		}
	}

	void setConsumerForTest(AngleDeltaConsumer consumer) {
		this.consumer = consumer;
	}

	void onRelativeMotion(float xrel, float yrel) {
		if (!this.active || (xrel == 0.0f && yrel == 0.0f)) {
			return;
		}

		synchronized (this.pendingLock) {
			this.pendingGameDX += xrel;
			this.pendingGameDY += yrel;
		}

		AngleDeltaConsumer sink = this.consumer;
		if (sink != null) {
			sink.accept(xrel * this.degreesPerCountX, yrel * this.degreesPerCountY);
		}
	}

	private boolean onSdlEvent(long userdata, long event) {
		if (event == 0L) {
			return true;
		}
		int type = MemoryUtil.memGetInt(event + SDL_MouseMotionEvent.TYPE);
		if (type != SDLEvents.SDL_EVENT_MOUSE_MOTION) {
			return true;
		}
		if (!this.active) {
			return true;
		}
		float xrel = MemoryUtil.memGetFloat(event + SDL_MouseMotionEvent.XREL);
		float yrel = MemoryUtil.memGetFloat(event + SDL_MouseMotionEvent.YREL);
		onRelativeMotion(xrel, yrel);
		return true;
	}
}
