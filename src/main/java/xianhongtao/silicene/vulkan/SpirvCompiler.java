package xianhongtao.silicene.vulkan;

import org.lwjgl.util.shaderc.Shaderc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class SpirvCompiler {
	private static final Map<String, byte[]> CACHE = new ConcurrentHashMap<>();

	private SpirvCompiler() {}

	public static byte[] compileComputeResource(String resourcePath) {
		return CACHE.computeIfAbsent(resourcePath, SpirvCompiler::compileComputeResourceUncached);
	}

	private static byte[] compileComputeResourceUncached(String resourcePath) {
		String source = readResource(resourcePath);
		return compile(resourcePath, source, Shaderc.shaderc_glsl_compute_shader);
	}

	public static byte[] compile(String sourceName, String glslSource, int shaderKind) {
		long compiler = Shaderc.shaderc_compiler_initialize();
		if (compiler == 0L) {
			throw new IllegalStateException("Failed to initialize shaderc compiler");
		}
		long options = Shaderc.shaderc_compile_options_initialize();
		if (options == 0L) {
			Shaderc.shaderc_compiler_release(compiler);
			throw new IllegalStateException("Failed to initialize shaderc compile options");
		}

		long result = 0L;
		try {
			Shaderc.shaderc_compile_options_set_target_env(
					options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_3);
			Shaderc.shaderc_compile_options_set_optimization_level(
					options, Shaderc.shaderc_optimization_level_performance);

			result = Shaderc.shaderc_compile_into_spv(compiler, glslSource, shaderKind, sourceName, "main", options);
			if (result == 0L) {
				throw new IllegalStateException("shaderc returned null result for " + sourceName);
			}

			int status = Shaderc.shaderc_result_get_compilation_status(result);
			if (status != Shaderc.shaderc_compilation_status_success) {
				String errorMessage = Shaderc.shaderc_result_get_error_message(result);
				throw new IllegalStateException(
						"Failed to compile shader " + sourceName + " (status=" + status + "): " + errorMessage);
			}

			ByteBuffer spirvBuffer = Shaderc.shaderc_result_get_bytes(result);
			if (spirvBuffer == null || spirvBuffer.remaining() == 0) {
				throw new IllegalStateException("Compiled SPIR-V output was empty for " + sourceName);
			}
			byte[] bytes = new byte[spirvBuffer.remaining()];
			spirvBuffer.get(bytes);
			return bytes;
		} finally {
			if (result != 0L) {
				Shaderc.shaderc_result_release(result);
			}
			Shaderc.shaderc_compile_options_release(options);
			Shaderc.shaderc_compiler_release(compiler);
		}
	}

	private static String readResource(String resourcePath) {
		String normalized = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
		ClassLoader loader = SpirvCompiler.class.getClassLoader();
		try (InputStream stream = loader.getResourceAsStream(normalized)) {
			if (stream == null) {
				throw new IllegalArgumentException("Shader resource not found on classpath: " + resourcePath);
			}
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalStateException("Failed to read shader resource: " + resourcePath, e);
		}
	}
}
