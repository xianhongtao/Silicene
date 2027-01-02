package xianhongtao.silicene.vulkan;

import xianhongtao.silicene.Silicene;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Coordinates GPU resource teardown and swapchain mutations so destruction only runs after
 * the async consumer thread and GPU fences are confirmed drained.
 */
public final class GpuLifecycleGate {
	private final Deque<Runnable> deferredDestroys = new ArrayDeque<>();

	/**
	 * Executes {@code pauseAndDrain} first; runs {@code safeMutation} and any queued deferred
	 * destroys only if the drain succeeds. Otherwise runs {@code onIncompleteDrain} (if provided)
	 * and drops queued native destroys to avoid GPU use-after-free.
	 */
	public synchronized boolean runWhenDrained(
			BooleanSupplier pauseAndDrain, Runnable safeMutation, Runnable onIncompleteDrain, String context) {
		Objects.requireNonNull(pauseAndDrain, "pauseAndDrain");
		boolean drained = pauseAndDrain.getAsBoolean();
		if (drained) {
			flushDeferredLocked();
			if (safeMutation != null) {
				safeMutation.run();
			}
			return true;
		}
		Silicene.LOGGER.error(
				"Skipping GPU resource mutation/destruction during {} after incomplete drain to avoid GPU use-after-free.",
				context);
		this.deferredDestroys.clear();
		if (onIncompleteDrain != null) {
			onIncompleteDrain.run();
		}
		return false;
	}

	/**
	 * Enqueues a native teardown action to run on the next confirmed GPU drain.
	 */
	public synchronized void deferDestroy(Runnable destroyAction) {
		this.deferredDestroys.addLast(Objects.requireNonNull(destroyAction, "destroyAction"));
	}

	/**
	 * Flushes queued destroy actions if {@code gpuDrained} is true, or discards them if false.
	 */
	public synchronized int flushDeferred(boolean gpuDrained, String context) {
		int count = this.deferredDestroys.size();
		if (count == 0) {
			return 0;
		}
		if (!gpuDrained) {
			Silicene.LOGGER.error(
					"Dropping {} deferred GPU destroy action(s) during {} after incomplete drain to avoid use-after-free.",
					count,
					context);
			this.deferredDestroys.clear();
			return 0;
		}
		return flushDeferredLocked();
	}

	public synchronized int pendingDestroyCount() {
		return this.deferredDestroys.size();
	}

	private int flushDeferredLocked() {
		int executed = 0;
		while (!this.deferredDestroys.isEmpty()) {
			Runnable action = this.deferredDestroys.removeFirst();
			action.run();
			executed++;
		}
		return executed;
	}
}
