package xianhongtao.silicene.warp;

import org.junit.jupiter.api.Test;
import xianhongtao.silicene.camera.PoseSampler;
import xianhongtao.silicene.state.ReprojectionLifecycleManager;
import xianhongtao.silicene.vulkan.MailboxGpuPool;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AsyncReprojectionThreadTest {

	@Test
	void fenceDrainTimeoutBlocksVulkanResourceDestruction() {
		assertTrue(AsyncReprojectionThread.canDestroyVulkanResources(true, true));
		assertFalse(AsyncReprojectionThread.canDestroyVulkanResources(true, false));
		assertFalse(AsyncReprojectionThread.canDestroyVulkanResources(false, true));
		assertFalse(AsyncReprojectionThread.canDestroyVulkanResources(false, false));
	}

	@Test
	void awaitThreadExitReturnsTrueWhenThreadTerminatesPromptly() {
		Thread worker = new Thread(() -> {}, "test-async-reproj-quick-exit");
		worker.setDaemon(true);
		worker.start();

		assertTrue(AsyncReprojectionThread.awaitThreadExit(worker, 1_000L));
		assertFalse(worker.isAlive());
	}

	@Test
	void awaitThreadExitReturnsFalseWhenThreadRemainsAlivePastTimeout() throws InterruptedException {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Thread stuck = new Thread(
				() -> {
					started.countDown();
					try {
						release.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException ignored) {
					}
				},
				"test-async-reproj-stuck");
		stuck.setDaemon(true);
		stuck.start();
		assertTrue(started.await(1, TimeUnit.SECONDS));

		try {
			assertFalse(AsyncReprojectionThread.awaitThreadExit(stuck, 50L));
			assertTrue(stuck.isAlive());
		} finally {
			release.countDown();
			stuck.join(1_000L);
		}
	}

	@Test
	void pauseAndDrainAndStopAndDestroyHandleIdleThreadWithoutDevice() {
		FrameMailbox mailbox = new FrameMailbox();
		AsyncReprojectionThread asyncThread = new AsyncReprojectionThread(
				new ReprojectionLifecycleManager(), new PoseSampler(), mailbox, new MailboxGpuPool());

		assertDoesNotThrow(asyncThread::pauseAndDrain);
		assertDoesNotThrow(() -> asyncThread.stopAndDestroy(null));
		assertFalse(asyncThread.isRunning());
	}

	@Test
	void runWhenDrainedExecutesMutationWhenIdleAndKeepsIdleState() {
		FrameMailbox mailbox = new FrameMailbox();
		AsyncReprojectionThread asyncThread = new AsyncReprojectionThread(
				new ReprojectionLifecycleManager(), new PoseSampler(), mailbox, new MailboxGpuPool());

		boolean[] ran = {false};
		boolean ok = asyncThread.runWhenDrained(() -> ran[0] = true, null, "test-idle-mutation");

		assertTrue(ok);
		assertTrue(ran[0]);
		assertFalse(asyncThread.isRunning());
	}
}
