# 第三方说明

Fabric API、Fabric Loader、Fabric Loom 和 Minecraft/Yarn 依赖继续使用各自的许可证与使用条款。本项目构建产物不分发 Minecraft 游戏文件。

## Minecraft Transit Railway 4.0.5 与 Transport Simulation Core

LCCMTR 随安装包内嵌基于 [Minecraft Transit Railway 4.0.5（Fabric 1.20.1）](https://modrinth.com/mod/mtr/version/5cxaj3g8) 修改的 `mtr` 模块，包括程序、资源和上游自带的第三方文件。Minecraft Transit Railway：Copyright (c) 2022 Jonathan Ho，MIT，见 `licenses/MTR-MIT.txt`。保留内层 JAR 原有许可文件。该分支由 LCCMTR 维护，并非 MTR 官方发行包。

`src/mtr/java/org/mtr/core/data/Vehicle.java` 和 `Siding.java` 源于 [Transport-Simulation-Core d408c82](https://github.com/Minecraft-Transit-Railway/Transport-Simulation-Core/tree/d408c82b4613dc82f81178460f5194dfcf2070bb)，Copyright (c) 2023 Jonathan Ho，MIT，见 `licenses/Transport-Simulation-Core-MIT.txt`。本项目适配了 Java 17 及发布包内的库路径，并将手动驾驶、调车、停站、时刻表和编组逻辑接入车辆与侧线仿真。其余 MTR 程序和资源沿用发布包。

`RailGeometryCore.java` 的水平曲线和竖直剖面计算移植自 Transport-Simulation-Core 的 `RailMath`（Copyright (c) 2023 Jonathan Ho，MIT，见 `licenses/Transport-Simulation-Core-MIT.txt`）。滚转时保持内轨标高的处理参考 ANTE / mtr-ante-alpha（Copyright (c) 2022-present Zbx1425，MIT）。

## 功能参考与衍生素材

参考 Yomi's Minecraft Transit Railway 的 `1.20.1` 分支中 `mtr/shunt`、`mtr/dispatch` 及网页调度的行为。YMTR 使用混合许可证，调车路径、网络和网页界面在本项目中按 MTR 4.0.5 的架构重新实现。来源为 [YMTR 仓库](https://github.com/yomi-china/Yomis-Minecraft-Transit-Railway)与 [MC 百科](https://www.mcmod.cn/class/24794.html)。

`assets/lccmtr/textures/entity/lift_opaque.png` 衍生自 Minecraft Transit Railway 4.0.5 的原始电梯纹理。Copyright (c) 2022 Jonathan Ho，MIT 许可证全文随 JAR 放在 `licenses/MTR-MIT.txt`。来源为 [MTR 仓库](https://github.com/Minecraft-Transit-Railway/Minecraft-Transit-Railway)。

## Node.js

调度网站随 JAR 分发 Linux x64 Node.js 24.24.0，在构建阶段校验归档 SHA-256。Windows x64 运行时由构建者可选提供。对应的 LICENSE 置于 `lccmtr-dispatch/` 的平台目录内。

## 可选本地素材（公开仓库不含以下文件）

- `assets/lccmtr/font/misans_regular.ttf` 与 `misans_bold.ttf`：原开发环境使用小米 MiSans 字体子集，字体版权归小米科技有限责任公司所有。请查阅 [MiSans 官方发布页面](https://hyperos.mi.com/font) 的许可条件。
- `assets/lccmtr/sounds/*.ogg`：原开发环境的驾驶室语音由 `tools/extract_cab_audio.py` 从外部录音提取。脚本及事件定义不包含音频本身。

上述素材不属于本项目的 GPL 授权范围。加入自备素材后，构建者需自行确认使用和再分发权限，并随分发物保留所需的许可与署名。
