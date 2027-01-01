# Silicene

English | [简体中文](docs/README.zh_CN.md)

An asynchronous reprojection mod for native Vulkan Minecraft.

## Comparison

Native rendering capped at **10 FPS**:

| Silicene OFF (Native 10 FPS) | Silicene ON (10 FPS + Async Reprojection) |
| :---: | :---: |
| ![Silicene OFF](docs/silicene_off_10fps.gif) | ![Silicene ON](docs/silicene_on_10fps.gif) |

## Features

Uses asynchronous reprojection to deliver a near-native high-framerate experience on performance-constrained hardware.

## Build

```bash
./gradlew build
```
