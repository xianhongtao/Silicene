package xianhongtao.silicene.vulkan;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GpuLifecycleGateTest {

	@Test
	void runWhenDrainedExecutesDeferredDestroysAndMutationInOrder() {
		GpuLifecycleGate gate = new GpuLifecycleGate();
		List<String> events = new ArrayList<>();

		gate.deferDestroy(() -> events.add("destroy-1"));
		gate.deferDestroy(() -> events.add("destroy-2"));
		assertEquals(2, gate.pendingDestroyCount());

		boolean ok = gate.runWhenDrained(
				() -> {
					events.add("drain");
					return true;
				},
				() -> events.add("mutate"),
				() -> events.add("incomplete"),
				"test-drain-ok");

		assertTrue(ok);
		assertEquals(0, gate.pendingDestroyCount());
		assertEquals(List.of("drain", "destroy-1", "destroy-2", "mutate"), events);
	}

	@Test
	void incompleteDrainSkipsNativeDestroysAndRunsFallback() {
		GpuLifecycleGate gate = new GpuLifecycleGate();
		List<String> events = new ArrayList<>();

		gate.deferDestroy(() -> events.add("unsafe-destroy"));

		boolean ok = gate.runWhenDrained(
				() -> {
					events.add("drain-timeout");
					return false;
				},
				() -> events.add("unsafe-mutate"),
				() -> events.add("clear-handles-only"),
				"test-drain-timeout");

		assertFalse(ok);
		assertEquals(0, gate.pendingDestroyCount());
		assertEquals(List.of("drain-timeout", "clear-handles-only"), events);
	}

	@Test
	void flushDeferredRespectsDrainFlag() {
		GpuLifecycleGate gate = new GpuLifecycleGate();
		List<String> events = new ArrayList<>();

		gate.deferDestroy(() -> events.add("a"));
		gate.deferDestroy(() -> events.add("b"));
		assertEquals(0, gate.flushDeferred(false, "abort"));
		assertTrue(events.isEmpty());
		assertEquals(0, gate.pendingDestroyCount());

		gate.deferDestroy(() -> events.add("c"));
		assertEquals(1, gate.flushDeferred(true, "safe"));
		assertEquals(List.of("c"), events);
	}
}
