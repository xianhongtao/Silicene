package xianhongtao.silicene.camera;

import com.mojang.blaze3d.platform.InputConstants;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HMODULE;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinUser;
import com.sun.jna.platform.win32.WinUser.MSG;
import com.sun.jna.platform.win32.WinUser.WNDCLASSEX;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import xianhongtao.silicene.Silicene;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-source Win32 Raw Input (WM_INPUT + RIDEV_INPUTSINK) listener running on a dedicated thread
 * so mouse deltas remain available at 1000Hz even while the MC main thread is blocked inside renderFrame().
 * Note: Win32 RegisterRawInputDevices is per-process, so registering here replaces SDL3's WM_INPUT target.
 * Relative counts are therefore forwarded back into MouseHandler when grabbed while also feeding PoseSampler.
 */
public final class Win32RawMouseInput {
	private static final int WM_INPUT = 0x00FF;
	private static final int WM_STOP = 0x8001; // WM_APP + 1
	private static final int WM_REREGISTER = 0x8002; // WM_APP + 2
	private static final int WM_QUIT = 0x0012;
	private static final int RIM_TYPEMOUSE = 0;
	private static final int RID_INPUT = 0x10000003;
	private static final int RIDEV_INPUTSINK = 0x00000100;
	private static final int RIDEV_REMOVE = 0x00000001;
	private static final short HID_USAGE_PAGE_GENERIC = 0x01;
	private static final short HID_USAGE_GENERIC_MOUSE = 0x02;
	private static final short MOUSE_MOVE_RELATIVE = 0;
	private static final int RI_MOUSE_LEFT_BUTTON_DOWN = 0x0001;
	private static final int RI_MOUSE_LEFT_BUTTON_UP = 0x0002;
	private static final int RI_MOUSE_RIGHT_BUTTON_DOWN = 0x0004;
	private static final int RI_MOUSE_RIGHT_BUTTON_UP = 0x0008;
	private static final int RI_MOUSE_MIDDLE_BUTTON_DOWN = 0x0010;
	private static final int RI_MOUSE_MIDDLE_BUTTON_UP = 0x0020;
	private static final int RI_MOUSE_BUTTON_4_DOWN = 0x0040;
	private static final int RI_MOUSE_BUTTON_4_UP = 0x0080;
	private static final int RI_MOUSE_BUTTON_5_DOWN = 0x0100;
	private static final int RI_MOUSE_BUTTON_5_UP = 0x0200;
	private static final int RI_MOUSE_WHEEL = 0x0400;
	private static final int RI_MOUSE_HWHEEL = 0x0800;
	private static final int RAWINPUT_HEADER_SIZE_64 = 24;
	private static final int RAWINPUT_HEADER_SIZE_32 = 16;
	private static final int RAWINPUT_BUFFER_SIZE = 128;
	private static final int ERROR_CLASS_ALREADY_EXISTS = 1410;
	private static final String WINDOW_CLASS_NAME = "SiliceneRawMouseSink";

	public record ButtonEvent(int button, int action) {}

	public record ScrollEvent(double deltaX, double deltaY) {}

	@FunctionalInterface
	public interface AngleDeltaConsumer {
		void accept(float dYawDeg, float dPitchDeg);
	}

	private static final boolean IS_WINDOWS =
			System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

	private volatile boolean running;
	private volatile boolean started;
	private volatile boolean forwardingActive;
	private volatile boolean active;
	private volatile float degreesPerCountX;
	private volatile float degreesPerCountY;
	private volatile AngleDeltaConsumer consumer;
	private volatile HWND messageWindow;
	private volatile boolean loggedFailure;

	private final AtomicLong pendingGameDX = new AtomicLong();
	private final AtomicLong pendingGameDY = new AtomicLong();
	private volatile long lastWmInputMoveNanos;
	private volatile long lastReregisterRequestNanos;
	private final ConcurrentLinkedQueue<ButtonEvent> pendingButtons = new ConcurrentLinkedQueue<>();
	private final ConcurrentLinkedQueue<ScrollEvent> pendingScrolls = new ConcurrentLinkedQueue<>();

	private Thread thread;

	public synchronized void start(AngleDeltaConsumer consumer) {
		if (!IS_WINDOWS || this.running) {
			return;
		}
		this.consumer = consumer;
		this.running = true;
		this.thread = new Thread(this::runMessageLoop, "silicene-raw-mouse");
		this.thread.setDaemon(true);
		this.thread.setPriority(Thread.MAX_PRIORITY - 1);
		this.thread.start();
	}

	public void setForwarding(boolean forwarding) {
		this.forwardingActive = forwarding;
		if (!forwarding) {
			clearPendingGameCounts();
		}
	}

	public boolean isForwardingActive() {
		return this.started && this.forwardingActive;
	}

	public void drainPendingGameCounts(long[] outDxDy) {
		outDxDy[0] = this.pendingGameDX.getAndSet(0L);
		outDxDy[1] = this.pendingGameDY.getAndSet(0L);
	}

	public void getPendingAngleDeltas(float[] outYawPitch) {
		outYawPitch[0] = this.pendingGameDX.get() * this.degreesPerCountX;
		outYawPitch[1] = this.pendingGameDY.get() * this.degreesPerCountY;
	}

	public void clearPendingGameCounts() {
		this.pendingGameDX.set(0L);
		this.pendingGameDY.set(0L);
		this.pendingButtons.clear();
		this.pendingScrolls.clear();
	}

	public ButtonEvent pollButtonEvent() {
		return this.pendingButtons.poll();
	}

	public ScrollEvent pollScrollEvent() {
		return this.pendingScrolls.poll();
	}

	public void reregisterDevice() {
		HWND hwnd = this.messageWindow;
		if (this.running && hwnd != null) {
			this.lastReregisterRequestNanos = System.nanoTime();
			try {
				User32.INSTANCE.PostMessage(hwnd, WM_REREGISTER, new WPARAM(0), new LPARAM(0));
			} catch (Throwable ignored) {
			}
		}
	}

	/**
	 * Detects when SDL3 silently reclaimed process-wide WM_INPUT registration (e.g. delayed WM_ACTIVATE
	 * after Alt-Tab): if SDL3 is delivering moves while our sink has seen no WM_INPUT for >50ms,
	 * re-register our device (throttled to 100ms) and return {@code true} so the caller does not drop
	 * the live SDL3 move event while reclaiming.
	 */
	public boolean checkAndReclaimIfStolenBySdl() {
		long now = System.nanoTime();
		if ((now - this.lastWmInputMoveNanos) > 50_000_000L) {
			if ((now - this.lastReregisterRequestNanos) > 100_000_000L) {
				reregisterDevice();
			}
			return true;
		}
		return false;
	}

	public void setActive(boolean active, float degreesPerCountX, float degreesPerCountY) {
		this.degreesPerCountX = degreesPerCountX;
		this.degreesPerCountY = degreesPerCountY;
		this.active = active;
	}

	public boolean isActive() {
		return this.active;
	}

	public boolean isStarted() {
		return this.started;
	}

	public synchronized void stop() {
		this.active = false;
		this.forwardingActive = false;
		clearPendingGameCounts();
		this.running = false;
		HWND hwnd = this.messageWindow;
		if (hwnd != null) {
			try {
				User32.INSTANCE.PostMessage(hwnd, WM_STOP, new WPARAM(0), new LPARAM(0));
			} catch (Throwable ignored) {
			}
		}
		Thread t = this.thread;
		if (t != null && t != Thread.currentThread()) {
			try {
				t.join(500L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		this.thread = null;
		this.messageWindow = null;
	}

	private void runMessageLoop() {
		if (!IS_WINDOWS) {
			return;
		}
		HMODULE hInst = null;
		HWND hwnd = null;
		boolean registeredClass = false;
		boolean registeredDevice = false;

		try (Memory rawBuf = new Memory(RAWINPUT_BUFFER_SIZE)) {
			final int headerSize = Native.POINTER_SIZE == 8 ? RAWINPUT_HEADER_SIZE_64 : RAWINPUT_HEADER_SIZE_32;
			final IntByReference pSize = new IntByReference(RAWINPUT_BUFFER_SIZE);

			hInst = Kernel32.INSTANCE.GetModuleHandle(null);
			WinUser.WindowProc wndProc = (window, uMsg, wParam, lParam) -> {
				if (uMsg == WM_INPUT) {
					handleWmInput(lParam, rawBuf, pSize, headerSize);
					return new LRESULT(0);
				}
				if (uMsg == WM_REREGISTER) {
					if (!registerMouseDevice(window)) {
						Silicene.LOGGER.warn(
								"Failed to re-register Win32 Raw Input mouse device: GetLastError={}",
								Kernel32.INSTANCE.GetLastError());
					}
					return new LRESULT(0);
				}
				if (uMsg == WM_STOP) {
					User32.INSTANCE.PostQuitMessage(0);
					return new LRESULT(0);
				}
				return User32.INSTANCE.DefWindowProc(window, uMsg, wParam, lParam);
			};

			WNDCLASSEX wndClass = new WNDCLASSEX();
			wndClass.cbSize = wndClass.size();
			wndClass.lpszClassName = WINDOW_CLASS_NAME;
			wndClass.lpfnWndProc = wndProc;
			wndClass.hInstance = hInst;
			if (User32.INSTANCE.RegisterClassEx(wndClass).intValue() != 0) {
				registeredClass = true;
			} else {
				int err = Kernel32.INSTANCE.GetLastError();
				if (err != ERROR_CLASS_ALREADY_EXISTS) {
					throw new IllegalStateException("RegisterClassEx failed: GetLastError=" + err);
				}
			}

			// Hidden 0x0 unshown tool window works cleanly with RIDEV_INPUTSINK across Windows sessions.
			hwnd = User32.INSTANCE.CreateWindowEx(
					0, WINDOW_CLASS_NAME, WINDOW_CLASS_NAME, 0, 0, 0, 0, 0, null, null, hInst, null);
			if (hwnd == null) {
				throw new IllegalStateException(
						"CreateWindowEx(HWND_MESSAGE) returned null: GetLastError=" + Kernel32.INSTANCE.GetLastError());
			}
			this.messageWindow = hwnd;

			if (!registerMouseDevice(hwnd)) {
				throw new IllegalStateException(
						"RegisterRawInputDevices failed: GetLastError=" + Kernel32.INSTANCE.GetLastError());
			}
			registeredDevice = true;
			this.started = true;

			Silicene.LOGGER.info("Silicene Win32 Raw Input mouse listener started.");

			MSG msg = new MSG();
			while (this.running) {
				int result = User32.INSTANCE.GetMessage(msg, hwnd, 0, 0);
				if (result <= 0) {
					break;
				}
				User32.INSTANCE.TranslateMessage(msg);
				User32.INSTANCE.DispatchMessage(msg);
			}
		} catch (Throwable t) {
			if (!this.loggedFailure) {
				this.loggedFailure = true;
				Silicene.LOGGER.warn(
						"Win32 Raw Input listener unavailable; falling back to main-thread mouse sampling.", t);
			}
		} finally {
			this.started = false;
			this.running = false;
			this.messageWindow = null;
			if (registeredDevice) {
				try {
					RAWINPUTDEVICE[] remove = new RAWINPUTDEVICE[] {new RAWINPUTDEVICE()};
					remove[0].usUsagePage = HID_USAGE_PAGE_GENERIC;
					remove[0].usUsage = HID_USAGE_GENERIC_MOUSE;
					remove[0].dwFlags = RIDEV_REMOVE;
					remove[0].hwndTarget = null;
					RawInputUser32.INSTANCE.RegisterRawInputDevices(remove, 1, remove[0].size());
				} catch (Throwable ignored) {
				}
			}
			if (hwnd != null) {
				try {
					User32.INSTANCE.DestroyWindow(hwnd);
				} catch (Throwable ignored) {
				}
			}
			if (registeredClass && hInst != null) {
				try {
					User32.INSTANCE.UnregisterClass(WINDOW_CLASS_NAME, hInst);
				} catch (Throwable ignored) {
				}
			}
		}
	}

	private boolean registerMouseDevice(HWND hwnd) {
		RAWINPUTDEVICE[] rid = new RAWINPUTDEVICE[] {new RAWINPUTDEVICE()};
		rid[0].usUsagePage = HID_USAGE_PAGE_GENERIC;
		rid[0].usUsage = HID_USAGE_GENERIC_MOUSE;
		rid[0].dwFlags = RIDEV_INPUTSINK;
		rid[0].hwndTarget = hwnd;
		return RawInputUser32.INSTANCE.RegisterRawInputDevices(rid, 1, rid[0].size());
	}

	private void handleWmInput(LPARAM lParam, Memory rawBuf, IntByReference pSize, int headerSize) {
		boolean forward = this.forwardingActive;
		boolean trackPose = this.active;
		if (!forward && !trackPose) {
			return;
		}
		AngleDeltaConsumer sink = trackPose ? this.consumer : null;

		pSize.setValue(RAWINPUT_BUFFER_SIZE);
		int read = RawInputUser32.INSTANCE.GetRawInputData(
				new Pointer(lParam.longValue()), RID_INPUT, rawBuf, pSize, headerSize);
		if (read <= 0 || read < headerSize + 20) {
			return;
		}

		int dwType = rawBuf.getInt(0);
		if (dwType != RIM_TYPEMOUSE) {
			return;
		}

		short usFlags = rawBuf.getShort(headerSize);
		int usButtonFlags = rawBuf.getShort(headerSize + 4) & 0xFFFF;
		short usButtonData = rawBuf.getShort(headerSize + 6);

		if (forward && usButtonFlags != 0) {
			enqueueButtonAndWheelEvents(usButtonFlags, usButtonData);
		}

		if ((usFlags & 1) != MOUSE_MOVE_RELATIVE) {
			return;
		}

		int dx = rawBuf.getInt(headerSize + 12);
		int dy = rawBuf.getInt(headerSize + 16);
		if (dx != 0 || dy != 0) {
			this.lastWmInputMoveNanos = System.nanoTime();
			if (forward) {
				this.pendingGameDX.addAndGet(dx);
				this.pendingGameDY.addAndGet(dy);
			}
			if (sink != null) {
				sink.accept(dx * this.degreesPerCountX, dy * this.degreesPerCountY);
			}
		}
	}

	private void enqueueButtonAndWheelEvents(int flags, short buttonData) {
		if ((flags & RI_MOUSE_LEFT_BUTTON_DOWN) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_LEFT, InputConstants.PRESS));
		}
		if ((flags & RI_MOUSE_LEFT_BUTTON_UP) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_LEFT, InputConstants.RELEASE));
		}
		if ((flags & RI_MOUSE_RIGHT_BUTTON_DOWN) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_RIGHT, InputConstants.PRESS));
		}
		if ((flags & RI_MOUSE_RIGHT_BUTTON_UP) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_RIGHT, InputConstants.RELEASE));
		}
		if ((flags & RI_MOUSE_MIDDLE_BUTTON_DOWN) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_MIDDLE, InputConstants.PRESS));
		}
		if ((flags & RI_MOUSE_MIDDLE_BUTTON_UP) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_MIDDLE, InputConstants.RELEASE));
		}
		if ((flags & RI_MOUSE_BUTTON_4_DOWN) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_4, InputConstants.PRESS));
		}
		if ((flags & RI_MOUSE_BUTTON_4_UP) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_4, InputConstants.RELEASE));
		}
		if ((flags & RI_MOUSE_BUTTON_5_DOWN) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_5, InputConstants.PRESS));
		}
		if ((flags & RI_MOUSE_BUTTON_5_UP) != 0) {
			this.pendingButtons.add(new ButtonEvent(InputConstants.MOUSE_BUTTON_5, InputConstants.RELEASE));
		}
		if ((flags & RI_MOUSE_WHEEL) != 0 && buttonData != 0) {
			this.pendingScrolls.add(new ScrollEvent(0.0, buttonData / 120.0));
		}
		if ((flags & RI_MOUSE_HWHEEL) != 0 && buttonData != 0) {
			this.pendingScrolls.add(new ScrollEvent(buttonData / 120.0, 0.0));
		}
	}

	private interface RawInputUser32 extends StdCallLibrary {
		RawInputUser32 INSTANCE = Native.load("user32", RawInputUser32.class);

		boolean RegisterRawInputDevices(RAWINPUTDEVICE[] pRawInputDevices, int uiNumDevices, int cbSize);

		int GetRawInputData(Pointer hRawInput, int uiCommand, Pointer pData, IntByReference pcbSize, int cbSizeHeader);
	}

	public static class RAWINPUTDEVICE extends Structure {
		public short usUsagePage;
		public short usUsage;
		public int dwFlags;
		public HWND hwndTarget;

		@Override
		protected List<String> getFieldOrder() {
			return List.of("usUsagePage", "usUsage", "dwFlags", "hwndTarget");
		}
	}
}
