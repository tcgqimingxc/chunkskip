# Chunk Skip（NeoForge 1.21.1）

按玩家水平速度降低“玩家视距驱动”的区块加载量，减少高速飞行/坐船/乘载具时的区块加载卡顿。

## 成品与构建

- 成品：`dist/chunkskip.jar`（同时由构建生成于 `build/libs/chunkskip.jar`，约 21 KB，无客户端代码、无额外依赖）
- 图标：`icon.png`，已打包为模组列表图标（`logoFile`）
- 目标：Minecraft 1.21.1 + NeoForge 21.1.x（用 NeoForge 21.1.228 源码编译，声明兼容 `[21.1.0,)`）
- Java：编译目标为 Java 21 字节码，可在 Java 21 / 25 运行
- 重新构建（需要 JDK 21）：`gradlew build`

## 行为

速度指**水平速度**（格/秒），载具取玩家与根载具位移中的较大值，兼容 Create Aeronautics / Sable 这类由载具带着玩家移动的情况。

| 阶段 | 行为 |
| --- | --- |
| `speed <= startSpeed`（默认 280 格/秒；按 1 格=1 米即 280 m/s = 1008 km/h） | 完全原版行为 |
| `startSpeed < speed < skipSpeed` | 视距从客户端请求值线性降到 `minViewDistance`（默认 4 个区块半径）；服务端也只保留该半径的玩家加载票据 |
| `speed >= skipSpeed`（默认 600 格/秒；即 600 m/s = 2160 km/h） | 硬跳过：默认 `skipViewDistance = 0`，**完全跳过**，不保留安全半径；客户端也不再接收玩家视距区块。可调大以保留 3×3（1）或 5×5（2）等安全区 |

实现上只替换**原版玩家视距来源**：被限速的玩家暂时从 `PlayerTicketTracker` 的来源集合中隐藏，普通降速阶段改用本模组的 `chunkskip_keepalive` 票据（等级 31）维持小范围安全区，并保留原版 ticking 票据；硬跳过且 `skipViewDistance = 0` 时不添加任何 KEEPALIVE 票据，也不向客户端保留任何视距区块。速度降低后自动恢复原版视距。

## 强加载区块

**强加载永远不会被跳过。** 本模组只新增/移除自己的 `chunkskip_keepalive` 票据，从不读取或移除：

- 原版 `/forceload` 的 `forced` 票据；
- NeoForge `TicketController` 的 `neoforge:*` 强加载票据；
- 其他模组自己添加的加载票据。

因此没有“跳过强加载”的配置开关；这是为保证兼容性而刻意做的硬约束。默认行为即“强加载不跳过”。

## 配置

文件：`config/chunkskip-common.toml`（NeoForge 自动生成）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 总开关 |
| `startSpeed` | `280.0` | 开始降视距的速度（格/秒，按 1 格=1 米即 m/s）；可调范围 `1.0`–`Double.MAX_VALUE` |
| `skipSpeed` | `600.0` | 进入硬跳过的速度（格/秒，按 1 格=1 米即 m/s）；可调范围 `1.0`–`Double.MAX_VALUE` |
| `minViewDistance` | `4` | 普通降速阶段的最小视距（区块半径，2–32） |
| `skipViewDistance` | `2` | 硬跳过时的安全半径（区块半径，2–32，不超过 minViewDistance） |
| `debugLogging` | `false` | 输出速度/模式/视距变化日志 |

减速有迟滞（低于 `startSpeed*0.85` 才恢复原版，低于 `skipSpeed*0.90` 才退出硬跳过），避免阈值附近反复抖动。

## 兼容性说明

- **Sodium**：纯服务端逻辑，没有客户端 Mixin，不触碰渲染/区块构建，设计上无冲突（Sodium 本身是客户端渲染模组）。
- **C2ME**：C2ME 的 Mixin 主要重写区块调度/票据传播；本模组只注入 `ChunkMap#getPlayerViewDistance` 与 `DistanceManager#addPlayer/removePlayer`，并走标准 `addTicket/removeTicket`。已对照 C2ME 0.4.0-alpha 的 Mixin 目标类做过冲突面分析，但**未做联合实机运行验证**。
- **Create Aeronautics / Sable**：速度采样会读取根载具位移；强加载票据和载具自身票据不会被移除。注意：硬跳过时玩家周围超出安全区的区块会卸载，视觉上会出现区块未加载景象，这是高速跳过加载的预期效果。
- **多人**：每个玩家独立计算；如果同一区块站着未限速玩家，该区块仍由原版来源加载（无法在不影响该玩家的前提下单独卸载）。
- **完全跳过的代价**：默认 `skipViewDistance = 0` 时，硬跳过阶段连玩家所在区块的玩家视距票据也不会保留，区块可能未加载，玩家可能落入虚空/出现客户端地形消失；强加载区块仍会正常加载。如只想大幅降载而不想冒险，建议把 `skipViewDistance` 设为 `2`。

## 已知限制与验证状态

- 已通过 NeoForge 21.1.228 + JDK 21 离线编译，生成 `build/libs/chunkskip.jar`。
- **尚未完成实机运行验证**：本机缺少离线运行所需的 `neoforge-21.1.228-moddev-config.json`，且 `maven.neoforged.net` 连接超时，无法启动开发服务器或进行玩家移动测试。因此 Mixin 运行时应用、真实高速移动下的票据变化、与 C2ME/Aeronautics 的联合运行都还需要在可联网或缓存完整的环境中跑一次确认。
- 运行时若发生未预期异常，模组会自动禁用并尽量把在线玩家恢复到原版加载状态；详细日志会记录在服务端日志中。

## 许可证

本项目以 [MIT License](LICENSE) 发布，版权归 tcgqimingxc 所有。

代码为原创实现，基于 NeoForge / Minecraft 1.21.1 官方 API 与反编译源码了解接口，未复制其他模组的代码；对 Sodium、C2ME、Create Aeronautics 仅做了兼容性目标分析，未包含其代码。`icon.png` 由项目作者提供。