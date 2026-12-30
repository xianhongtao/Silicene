package xianhongtao.silicene.state;

import xianhongtao.silicene.Silicene;

public final class ReprojectionLifecycleManager {
	private volatile ReprojectionState state = ReprojectionState.INACTIVE;
	private volatile boolean vulkanBackendAvailable;
	private volatile boolean windowMinimized;
	private int stableFramesAfterReset;
	private volatile Runnable drainCallback = () -> {};

	public void setDrainCallback(Runnable drainCallback) {
		this.drainCallback = drainCallback != null ? drainCallback : () -> {};
	}

	public ReprojectionState getState() {
		return this.state;
	}

	public boolean isActive() {
		return this.state == ReprojectionState.ACTIVE;
	}

	public boolean isVulkanBackendAvailable() {
		return this.vulkanBackendAvailable;
	}

	public boolean isWindowMinimized() {
		return this.windowMinimized;
	}

	public synchronized void setVulkanBackendAvailable(boolean available) {
		this.vulkanBackendAvailable = available;
		if (!available && this.state == ReprojectionState.ACTIVE) {
			requestReset(ResetReason.BACKEND_UNAVAILABLE);
		}
	}

	public synchronized void setWindowMinimized(boolean minimized) {
		this.windowMinimized = minimized;
		if (minimized && this.state == ReprojectionState.ACTIVE) {
			requestReset(ResetReason.WINDOW_MINIMIZE);
		} else if (minimized) {
			this.stableFramesAfterReset = 0;
		}
	}

	public synchronized void onLevelAttached() {
		if (this.state == ReprojectionState.ACTIVE) {
			requestReset(ResetReason.LEVEL_CHANGE);
		} else if (this.state == ReprojectionState.INACTIVE || this.state == ReprojectionState.DISCONNECTED) {
			this.stableFramesAfterReset = 0;
			this.state = ReprojectionState.INACTIVE;
		}
	}

	public synchronized void requestReset(ResetReason reason) {
		if (this.state == ReprojectionState.DRAINING_RESET || this.state == ReprojectionState.SHUTDOWN) {
			return;
		}
		if (this.state == ReprojectionState.DISCONNECTED) {
			// Closing from the title screen is terminal, but disconnect already drained the world.
			if (reason == ResetReason.SHUTDOWN) {
				this.state = ReprojectionState.SHUTDOWN;
			}
			return;
		}
		ReprojectionState previous = this.state;
		this.state = ReprojectionState.DRAINING_RESET;
		this.stableFramesAfterReset = 0;
		if (previous == ReprojectionState.ACTIVE) {
			Silicene.LOGGER.debug("Entering DRAINING_RESET due to {}", reason);
		}
		try {
			this.drainCallback.run();
		} finally {
			// Disconnect screens can render while Minecraft still references the old level.
			this.state = switch (reason) {
				case DISCONNECT -> ReprojectionState.DISCONNECTED;
				case SHUTDOWN -> ReprojectionState.SHUTDOWN;
				default -> ReprojectionState.INACTIVE;
			};
		}
	}

	public synchronized void onFrameCompleted(boolean configEnabled, boolean inWorld) {
		if (!this.vulkanBackendAvailable) {
			if (this.state == ReprojectionState.ACTIVE) {
				requestReset(ResetReason.BACKEND_UNAVAILABLE);
			}
			this.stableFramesAfterReset = 0;
			return;
		}
		if (!configEnabled) {
			if (this.state == ReprojectionState.ACTIVE) {
				requestReset(ResetReason.CONFIG_DISABLED);
			}
			this.stableFramesAfterReset = 0;
			return;
		}
		if (this.windowMinimized) {
			if (this.state == ReprojectionState.ACTIVE) {
				requestReset(ResetReason.WINDOW_MINIMIZE);
			}
			this.stableFramesAfterReset = 0;
			return;
		}
		if (!inWorld) {
			if (this.state == ReprojectionState.ACTIVE) {
				requestReset(ResetReason.LEVEL_CHANGE);
			}
			this.stableFramesAfterReset = 0;
			return;
		}
		if (this.state == ReprojectionState.INACTIVE) {
			this.stableFramesAfterReset++;
			if (this.stableFramesAfterReset >= 1) {
				this.state = ReprojectionState.ACTIVE;
				Silicene.LOGGER.debug("Transitioned reprojection lifecycle to ACTIVE");
			}
		}
	}
}
