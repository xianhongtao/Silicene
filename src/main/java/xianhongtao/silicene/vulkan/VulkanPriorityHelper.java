package xianhongtao.silicene.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueue;
import com.mojang.renderpearl.util.dx.d3d12.D3D12CommandQueueDesc;
import com.mojang.renderpearl.util.dx.d3d12.D3D12Device;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTGlobalPriority;
import org.lwjgl.vulkan.EXTGlobalPriorityQuery;
import org.lwjgl.vulkan.GOOGLEDisplayTiming;
import org.lwjgl.vulkan.KHRGlobalPriority;
import org.lwjgl.vulkan.KHRPresentWait;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueGlobalPriorityCreateInfoKHR;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueueFamilyGlobalPriorityProperties;
import org.lwjgl.vulkan.VkQueueFamilyGlobalPriorityPropertiesKHR;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkQueueFamilyProperties2;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import xianhongtao.silicene.Silicene;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Configures Vulkan queue global/local priorities at device creation and CONCURRENT swapchain sharing
 * so the async reprojection compute queue can legally access swapchain images and preempt heavy
 * graphics workloads under full shader load.
 */
public final class VulkanPriorityHelper {
	private static final int D3D12_COMMAND_QUEUE_PRIORITY_NORMAL = 0;
	private static final int D3D12_COMMAND_QUEUE_PRIORITY_HIGH = 100;
	private static final int D3D12_COMMAND_QUEUE_PRIORITY_GLOBAL_REALTIME = 10000;

	private static volatile boolean computeQueueSupportsPresent;
	private static volatile String grantedComputePriorityDesc = "default";
	private static volatile String grantedD3D12PriorityDesc = "NORMAL";

	private VulkanPriorityHelper() {}

	public static boolean canComputeQueuePresent() {
		return computeQueueSupportsPresent;
	}

	public static String grantedComputePriorityDesc() {
		return grantedComputePriorityDesc;
	}

	public static String grantedD3D12PriorityDesc() {
		return grantedD3D12PriorityDesc;
	}

	public static D3D12CommandQueue createHighPriorityD3D12Queue(D3D12Device d3d12Device, D3D12CommandQueueDesc desc) {
		int[] candidates = new int[] {
			D3D12_COMMAND_QUEUE_PRIORITY_GLOBAL_REALTIME,
			D3D12_COMMAND_QUEUE_PRIORITY_HIGH,
			D3D12_COMMAND_QUEUE_PRIORITY_NORMAL
		};
		String[] names = new String[] {"REALTIME", "HIGH", "NORMAL"};
		for (int i = 0; i < candidates.length; i++) {
			desc.priority(candidates[i]);
			try {
				D3D12CommandQueue queue = d3d12Device.createCommandQueue(desc);
				grantedD3D12PriorityDesc = names[i];
				Silicene.LOGGER.info("Silicene D3D12 present queue created with priority={}.", names[i]);
				return queue;
			} catch (Throwable t) {
				if (i == candidates.length - 1) {
					throw t;
				}
				Silicene.LOGGER.info(
						"Silicene D3D12 present queue priority {} unavailable; trying next fallback.", names[i]);
			}
		}
		desc.priority(D3D12_COMMAND_QUEUE_PRIORITY_NORMAL);
		grantedD3D12PriorityDesc = "NORMAL";
		return d3d12Device.createCommandQueue(desc);
	}

	public static int createImportedImageWithComputeSharing(
			VulkanDevice device,
			VkDevice vkDevice,
			VkImageCreateInfo createInfo,
			VkAllocationCallbacks allocator,
			LongBuffer pImage) {
		int graphicsFamily = device.graphicsQueue().queueFamilyIndex();
		VulkanQueue compute = device.computeQueue();
		int computeFamily = compute != null ? compute.queueFamilyIndex() : graphicsFamily;
		if (computeFamily == graphicsFamily) {
			return VK12.vkCreateImage(vkDevice, createInfo, allocator, pImage);
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkImageCreateInfo patched = VkImageCreateInfo.calloc(stack).set(createInfo);
			patched.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT);
			patched.pQueueFamilyIndices(stack.ints(graphicsFamily, computeFamily));
			return VK12.vkCreateImage(vkDevice, patched, allocator, pImage);
		}
	}

	public static int createDeviceWithComputePriority(
			VkPhysicalDevice physicalDevice,
			VkDeviceCreateInfo originalCreateInfo,
			VkAllocationCallbacks allocator,
			PointerBuffer pDevice) {
		try {
			Set<String> availableExts = enumerateDeviceExtensions(physicalDevice);
			boolean hasKhrGlobalPriority =
					availableExts.contains(KHRGlobalPriority.VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME);
			boolean hasExtGlobalPriority =
					availableExts.contains(EXTGlobalPriority.VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME);
			boolean hasExtGlobalPriorityQuery =
					availableExts.contains(EXTGlobalPriorityQuery.VK_EXT_GLOBAL_PRIORITY_QUERY_EXTENSION_NAME);
			boolean hasPresentWait = availableExts.contains(KHRPresentWait.VK_KHR_PRESENT_WAIT_EXTENSION_NAME);
			boolean hasDisplayTiming =
					availableExts.contains(GOOGLEDisplayTiming.VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME);

			String priorityExtName = hasKhrGlobalPriority
					? KHRGlobalPriority.VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME
					: (hasExtGlobalPriority ? EXTGlobalPriority.VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME : null);
			boolean canQueryGlobalPriorities = hasKhrGlobalPriority || hasExtGlobalPriorityQuery;

			List<QueueFamilyInfo> families = queryQueueFamilies(physicalDevice, canQueryGlobalPriorities);
			logHardwareCapabilities(priorityExtName, hasPresentWait, hasDisplayTiming, families);

			VkDeviceQueueCreateInfo.Buffer origQueues = originalCreateInfo.pQueueCreateInfos();
			int queueCreateCount = originalCreateInfo.queueCreateInfoCount();
			if (origQueues == null || queueCreateCount <= 0) {
				return VK12.vkCreateDevice(physicalDevice, originalCreateInfo, allocator, pDevice);
			}

			int computeFamily = -1;
			for (int i = 0; i < queueCreateCount; i++) {
				int famIdx = origQueues.get(i).queueFamilyIndex();
				if (famIdx >= 0 && famIdx < families.size()) {
					int flags = families.get(famIdx).flags;
					boolean hasCompute = (flags & VK10.VK_QUEUE_COMPUTE_BIT) != 0;
					boolean hasGraphics = (flags & VK10.VK_QUEUE_GRAPHICS_BIT) != 0;
					if (hasCompute && !hasGraphics) {
						computeFamily = famIdx;
						break;
					}
				}
			}

			List<Integer> globalPriorityAttempts = new ArrayList<>(3);
			if (computeFamily >= 0 && priorityExtName != null) {
				QueueFamilyInfo computeInfo = families.get(computeFamily);
				boolean queryPopulated = !computeInfo.globalPriorities.isEmpty();
				if (!queryPopulated
						|| computeInfo.globalPriorities.contains(
								KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR)) {
					globalPriorityAttempts.add(KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR);
				}
				if (!queryPopulated
						|| computeInfo.globalPriorities.contains(KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR)) {
					globalPriorityAttempts.add(KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR);
				}
			}
			// Always include local-priority-only fallback (compute=1.0, graphics=0.5).
			globalPriorityAttempts.add(0);

			for (int globalPriority : globalPriorityAttempts) {
				int res = attemptCreateDevice(
						physicalDevice,
						originalCreateInfo,
						allocator,
						pDevice,
						computeFamily,
						globalPriority,
						priorityExtName);
				if (res == VK10.VK_SUCCESS) {
					if (computeFamily >= 0) {
						grantedComputePriorityDesc =
								globalPriority != 0 ? priorityName(globalPriority) + "+1.0" : "local-1.0";
					} else {
						grantedComputePriorityDesc = "shared-graphics";
					}
					Silicene.LOGGER.info(
							"Silicene Vulkan device created with computeFamily={}, priority={}, ext={}",
							computeFamily,
							grantedComputePriorityDesc,
							globalPriority != 0 ? priorityExtName : "none");
					return VK10.VK_SUCCESS;
				}
				Silicene.LOGGER.info(
						"Silicene Vulkan queue priority {} on family {} returned VkResult={}; trying next fallback.",
						globalPriority != 0 ? priorityName(globalPriority) : "local-1.0",
						computeFamily,
						res);
			}
		} catch (Throwable t) {
			Silicene.LOGGER.warn("Silicene Vulkan priority setup failed; falling back to stock vkCreateDevice.", t);
		}

		grantedComputePriorityDesc = "stock";
		return VK12.vkCreateDevice(physicalDevice, originalCreateInfo, allocator, pDevice);
	}

	private static int attemptCreateDevice(
			VkPhysicalDevice physicalDevice,
			VkDeviceCreateInfo originalCreateInfo,
			VkAllocationCallbacks allocator,
			PointerBuffer pDevice,
			int computeFamily,
			int globalPriority,
			String priorityExtName) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDeviceCreateInfo patchedCreateInfo =
					VkDeviceCreateInfo.calloc(stack).set(originalCreateInfo);

			int queueCount = originalCreateInfo.queueCreateInfoCount();
			VkDeviceQueueCreateInfo.Buffer origQueues = originalCreateInfo.pQueueCreateInfos();
			VkDeviceQueueCreateInfo.Buffer patchedQueues = VkDeviceQueueCreateInfo.calloc(queueCount, stack);

			for (int i = 0; i < queueCount; i++) {
				VkDeviceQueueCreateInfo src = origQueues.get(i);
				VkDeviceQueueCreateInfo dst = patchedQueues.get(i);
				dst.set(src);

				int famIdx = src.queueFamilyIndex();
				int countInFamily = src.queueCount();
				float localPrio = (famIdx == computeFamily) ? 1.0f : 0.5f;
				FloatBuffer prios = stack.mallocFloat(countInFamily);
				for (int q = 0; q < countInFamily; q++) {
					prios.put(q, localPrio);
				}
				dst.pQueuePriorities(prios);

				if (famIdx == computeFamily && globalPriority != 0) {
					VkDeviceQueueGlobalPriorityCreateInfoKHR globalPrioInfo =
							VkDeviceQueueGlobalPriorityCreateInfoKHR.calloc(stack)
									.sType$Default()
									.pNext(src.pNext())
									.globalPriority(globalPriority);
					dst.pNext(globalPrioInfo.address());
				}
			}
			patchedCreateInfo.pQueueCreateInfos(patchedQueues);

			if (globalPriority != 0 && priorityExtName != null) {
				int origExtCount = originalCreateInfo.enabledExtensionCount();
				PointerBuffer origExts = originalCreateInfo.ppEnabledExtensionNames();
				boolean alreadyEnabled = false;
				for (int i = 0; i < origExtCount; i++) {
					if (priorityExtName.equals(MemoryUtil.memUTF8(origExts.get(i)))) {
						alreadyEnabled = true;
						break;
					}
				}
				if (!alreadyEnabled) {
					PointerBuffer patchedExts = stack.mallocPointer(origExtCount + 1);
					for (int i = 0; i < origExtCount; i++) {
						patchedExts.put(i, origExts.get(i));
					}
					patchedExts.put(origExtCount, stack.UTF8(priorityExtName));
					patchedCreateInfo.ppEnabledExtensionNames(patchedExts);
				}
			}

			return VK12.vkCreateDevice(physicalDevice, patchedCreateInfo, allocator, pDevice);
		}
	}

	public static int createSwapchainWithComputeSharing(
			VulkanDevice device,
			long surface,
			VkDevice vkDevice,
			VkSwapchainCreateInfoKHR createInfo,
			VkAllocationCallbacks allocator,
			LongBuffer pSwapchain) {
		int graphicsFamily = device.graphicsQueue().queueFamilyIndex();
		VulkanQueue compute = device.computeQueue();
		int computeFamily = compute != null ? compute.queueFamilyIndex() : graphicsFamily;

		if (computeFamily == graphicsFamily) {
			computeQueueSupportsPresent = true;
			return KHRSwapchain.vkCreateSwapchainKHR(vkDevice, createInfo, allocator, pSwapchain);
		}

		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer pSupported = stack.callocInt(1);
			int supRes = KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(
					vkDevice.getPhysicalDevice(), computeFamily, surface, pSupported);
			boolean canPresent = (supRes == VK10.VK_SUCCESS && pSupported.get(0) == VK10.VK_TRUE);
			computeQueueSupportsPresent = canPresent;

			VkSwapchainCreateInfoKHR patched =
					VkSwapchainCreateInfoKHR.calloc(stack).set(createInfo);
			patched.imageSharingMode(VK10.VK_SHARING_MODE_CONCURRENT);
			patched.pQueueFamilyIndices(stack.ints(graphicsFamily, computeFamily));

			Silicene.LOGGER.info(
					"Silicene swapchain sharing: CONCURRENT [graphics={}, compute={}], computeFamilyCanPresent={}",
					graphicsFamily,
					computeFamily,
					canPresent);
			return KHRSwapchain.vkCreateSwapchainKHR(vkDevice, patched, allocator, pSwapchain);
		}
	}

	private static Set<String> enumerateDeviceExtensions(VkPhysicalDevice physicalDevice) {
		Set<String> exts = new HashSet<>();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer pCount = stack.callocInt(1);
			if (VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (CharSequence) null, pCount, null)
					!= VK10.VK_SUCCESS) {
				return exts;
			}
			int count = pCount.get(0);
			if (count <= 0) {
				return exts;
			}
			VkExtensionProperties.Buffer props = VkExtensionProperties.calloc(count);
			try {
				if (VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (CharSequence) null, pCount, props)
						== VK10.VK_SUCCESS) {
					for (int i = 0; i < count; i++) {
						exts.add(props.get(i).extensionNameString());
					}
				}
			} finally {
				props.free();
			}
		}
		return exts;
	}

	private static List<QueueFamilyInfo> queryQueueFamilies(
			VkPhysicalDevice physicalDevice, boolean queryGlobalPriorities) {
		List<QueueFamilyInfo> result = new ArrayList<>();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer pCount = stack.callocInt(1);
			VK11.vkGetPhysicalDeviceQueueFamilyProperties2(physicalDevice, pCount, null);
			int count = pCount.get(0);
			if (count <= 0) {
				return result;
			}
			VkQueueFamilyProperties2.Buffer props2 = VkQueueFamilyProperties2.calloc(count, stack);
			VkQueueFamilyGlobalPriorityPropertiesKHR.Buffer globalProps =
					queryGlobalPriorities ? VkQueueFamilyGlobalPriorityPropertiesKHR.calloc(count, stack) : null;
			for (int i = 0; i < count; i++) {
				props2.get(i).sType$Default();
				if (globalProps != null) {
					globalProps.get(i).sType$Default();
					props2.get(i).pNext(globalProps.get(i));
				}
			}
			VK11.vkGetPhysicalDeviceQueueFamilyProperties2(physicalDevice, pCount, props2);
			for (int i = 0; i < count; i++) {
				VkQueueFamilyProperties qfp = props2.get(i).queueFamilyProperties();
				List<Integer> prios = new ArrayList<>();
				if (globalProps != null) {
					VkQueueFamilyGlobalPriorityProperties gp = globalProps.get(i);
					int n = Math.min(gp.priorityCount(), KHRGlobalPriority.VK_MAX_GLOBAL_PRIORITY_SIZE_KHR);
					for (int j = 0; j < n; j++) {
						prios.add(gp.priorities(j));
					}
				}
				result.add(new QueueFamilyInfo(i, qfp.queueFlags(), qfp.queueCount(), prios));
			}
		}
		return result;
	}

	private static void logHardwareCapabilities(
			String priorityExtName, boolean hasPresentWait, boolean hasDisplayTiming, List<QueueFamilyInfo> families) {
		StringBuilder sb = new StringBuilder();
		sb.append("Silicene Vulkan caps: priorityExt=")
				.append(priorityExtName != null ? priorityExtName : "none")
				.append(", presentWait=")
				.append(hasPresentWait)
				.append(", displayTiming=")
				.append(hasDisplayTiming)
				.append(", families=[");
		for (int i = 0; i < families.size(); i++) {
			if (i > 0) {
				sb.append("; ");
			}
			QueueFamilyInfo f = families.get(i);
			sb.append(f.index)
					.append("{flags=")
					.append(formatQueueFlags(f.flags))
					.append(",cnt=")
					.append(f.count);
			if (!f.globalPriorities.isEmpty()) {
				sb.append(",prio=");
				for (int j = 0; j < f.globalPriorities.size(); j++) {
					if (j > 0) {
						sb.append('|');
					}
					sb.append(priorityName(f.globalPriorities.get(j)));
				}
			}
			sb.append('}');
		}
		sb.append(']');
		Silicene.LOGGER.info(sb.toString());
	}

	private static String formatQueueFlags(int flags) {
		StringBuilder sb = new StringBuilder();
		if ((flags & VK10.VK_QUEUE_GRAPHICS_BIT) != 0) sb.append('G');
		if ((flags & VK10.VK_QUEUE_COMPUTE_BIT) != 0) sb.append('C');
		if ((flags & VK10.VK_QUEUE_TRANSFER_BIT) != 0) sb.append('T');
		if ((flags & VK10.VK_QUEUE_SPARSE_BINDING_BIT) != 0) sb.append('S');
		return sb.isEmpty() ? "0" : sb.toString();
	}

	private static String priorityName(int priority) {
		return switch (priority) {
			case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR -> "LOW";
			case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_MEDIUM_KHR -> "MEDIUM";
			case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_HIGH_KHR -> "HIGH";
			case KHRGlobalPriority.VK_QUEUE_GLOBAL_PRIORITY_REALTIME_KHR -> "REALTIME";
			default -> String.valueOf(priority);
		};
	}

	private record QueueFamilyInfo(int index, int flags, int count, List<Integer> globalPriorities) {}
}
