# 上游代码来源与修改说明

羊跳跳不是 GKD 官方应用，与 GKD 项目无隶属关系。本项目在规则执行层直接内联了 GKD 的源码，
并按 GPL-3.0 的要求在此说明来源、范围与修改。

## 一、上游项目

| 项 | 值 |
|---|---|
| 项目 | GKD |
| 仓库 | https://github.com/gkd-kit/gkd |
| 版本 | v1.13.2 |
| 提交 | `301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d` |
| 提交日期 | 2026-11-13 |
| 许可证 | GPL-3.0-only |
| 官网 | https://gkd.li/ |

获取与本项目内联版本对应的上游原始代码：

```bash
git clone https://github.com/gkd-kit/gkd.git
cd gkd
git checkout 301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d
```

## 二、内联范围

上游代码的主体位于 `app/src/main/java/li/gkd/`，共 121 个 Kotlin 文件，**保留上游原始包名 `li.gkd`**
以便与项目自有代码（`com.sheepskip.app`）区分，也便于日后与上游逐文件比对。
此外还有少量宿主适配代码位于 `com.sheepskip.app` 下，同样改编自上游，见本节末尾。

| 本项目路径 | 对应上游模块 | 职责 |
|---|---|---|
| `li/gkd/selector/`（含 `engine/`、`property/`、`relation/`、`syntax/`） | `gkd-selector` | 高级选择器的解析、类型检查与匹配引擎 |
| `li/gkd/app/matching/` | `gkd-app` 的 `matching` | 规则匹配主流程、节点查询、动作执行 |
| `li/gkd/app/matching/action/` | `gkd-app` 的 `matching/action` | 点击、手势、返回等动作实现 |
| `li/gkd/app/matching/diagnostics/` | `gkd-app` 的 `commonMain/matching/diagnostics` | 匹配阶段诊断（21 个文件，2 个有修改，见第三节） |
| `li/gkd/app/rule/` | `gkd-app` 的 `rule` | 规则数据模型、分组与字段语义 |
| `li/gkd/app/subscription/` | `gkd-app` 的 `subscription` | 订阅解析、字段校验、位置计算 |
| `li/gkd/app/model/`、`app/data/`、`app/util/`、`app/settings/`、`app/priv/`、`db/` | `gkd-app` 对应目录 | 数据模型、工具函数、权限与数据库适配 |

### 文件级对应关系

按包路径映射到上游非测试源码，并把 CRLF 统一为 LF 后比较，这 121 个文件的构成如下：

| 类别 | 数量 | 说明 |
|---|---|---|
| 内容相同 | 78 | 含仅换行差异，逻辑未改 |
| 内容有修改 | 38 | 见第三节，多为宿主适配 |
| 无同路径对应 | 5 | `ExecutionMetadata.kt`、`ExecutionForeground.kt`、`ExecutionNode.kt`、`ExecutionPlatform.kt`、`ExecutionConfig.kt` |

复现方法：递归枚举 `app/src/main/java/li/gkd/` 的 `.kt` 文件，按包路径匹配上游
`gkd-*/src/*/kotlin/li/gkd/` 下的非测试源码；先逐字节比较，再把两侧 CRLF 统一为 LF 比较，
其余归为内容修改。换行归一方式不同会让「相同」与「仅换行」的归类相差几个文件，
不影响「内容修改」与「无对应」两项。

**「无同路径对应」不等于原创。** 这 5 个文件是按本项目宿主需要新增的适配层，
但它们服务的调用链仍来自上游。这组统计只描述文件层面的对应关系，
不能换算为整个仓库的原创比例。

### `li/gkd/` 之外的代码

`li/gkd/` 之外并非全部为本项目原创，部分宿主适配代码同样改编自上游：

- `com.sheepskip.app.engine.GkdExecutionHost` —— 文件头注明 Adapted from GKD `301e7e0`
  的 `AndroidMatchHost`（有界事件批处理、独立获取 source/root、页面自有节点、原生串行匹配）
- `com.sheepskip.app.priv.AutomationConnection` —— 注释注明沿用上游的
  UiAutomation / privileged-manager 桥接，未另建匹配引擎

其余界面、设置、记录、保活与权限代码为本项目编写。

## 三、本项目对上游代码的修改

按性质分为四类，均为适配宿主所需，未改变规则的匹配语义：

**1. 宿主服务替换**

上游动作执行直接依赖 GKD 自身的无障碍服务类（`li.gkd.app.service.A11yService`）。本项目将相关引用
改为羊跳跳的宿主服务 `com.sheepskip.app.SkipService`，并新增 `LiveAccessibilityNodeAdapter`
把 Android `AccessibilityNodeInfo` 适配到上游的 `NodeAdapter` 接口。

**2. 动作保护注入**

新增 `com.sheepskip.app.engine.GkdActionGuard`，在动作提交前插入支付页、验证码页、未知金融页
与误触风险的判定。上游的点击入口（`ActionPerformer` 等）在提交动作前调用该守卫，
被判定为风险时放弃本次动作。这是本项目相对上游最主要的行为差异。

**3. 诊断目录**

`li/gkd/app/matching/diagnostics/` 与上游 `commonMain` 对应目录基本一致：上游 22 个文件，
本项目 21 个，其中 19 个与上游逐字节相同或仅换行不同，2 个有内容修改
（`DiagnosticCapture.kt`、`MatchDiagnosticRuntime.kt`），上游另有 `MatchDiagnosticFiles.kt`
未纳入。本项目未在该目录新增文件。

诊断代码供应用内的运行日志与规则调试页面消费，只读不写，不影响匹配与动作结果。

**4. 调度与生命周期接入**

规则运行态、配额与冷却状态由 `com.sheepskip.app.engine` 下的 `GkdExecutionHost`、
`NativeRuleSchedule` 等类驱动，替换上游基于自身 Application 与前台服务的调度外壳。
字段语义（`actionMaximum`、`matchTime`、`resetMatch`、共享 Key 等）沿用上游定义，
未自造同义时间闸。

当前执行链走 GKD 的 `RuleRuntime`、`A11yQueryContext`、`ActionPerformer`。
`RuleEngine.kt` 在原生会话建立后即停用旧扫描器（`GkdExecutionHost.READY_FOR_DEVICE`
为真时直接返回）。仓库中仍保留 `NativeRuleRuntime`、`LiveAccessibilityNodeAdapter`
等早期实现，**它们不在当前执行链上**，不能仅凭文件存在判断现行逻辑。

## 四、未内联的上游部分

以下上游能力本项目未使用，因此不在仓库中：

- GKD 的 Compose 界面层（`gkd-app` 的 UI 包）——羊跳跳有自己的界面
- 快照审查（inspect）相关代码
- 上游的多模块 Gradle 构建与 KMP 配置——本项目将所需源码收拢进单一 `app` 模块

## 五、第三方组件

| 组件 | 版本 | 许可证 | 上游 |
|---|---|---|---|
| Shizuku API / Provider | 13.1.5 | MIT | https://github.com/RikkaApps/Shizuku-API |
| kotlin-json5 | 0.8.0 | Apache-2.0 | https://github.com/lisonge/kotlin-json5 |
| kotlinx.serialization | 1.12.0 | Apache-2.0 | https://github.com/Kotlin/kotlinx.serialization |
| BouncyCastle | 见构建脚本 | MIT 风格 | https://www.bouncycastle.org/ |
| LibADB | 见构建脚本 | Apache-2.0 | https://github.com/MuntashirAkon/libadb-android |
| SPAKE2 | 见构建脚本 | LGPL-3.0 | https://github.com/MuntashirAkon/libadb-android |

许可证全文随应用打包在 `app/src/main/assets/open_source/`，也可在应用内「设置 → 声明 → 开源声明」离线阅读。

## 六、规则数据

内置规则库来自社区续更项目 [Lin-arm/GKD_subscription](https://github.com/Lin-arm/GKD_subscription)，
以 GKD 原生规则格式（`app/src/main/assets/gkd.json5`）随应用分发。

规则数据是数据而非代码，不因随应用打包而自动适用本项目的 GPL-3.0 许可。二次分发这些规则前，
请自行核对该订阅项目的传播条款。

## 七、许可证

本项目整体（含内联的 GKD 代码及本项目对其所做的修改）以 **GPL-3.0-only** 发布，
全文见仓库根目录 [LICENSE](../LICENSE)。

内联的上游代码版权归 GKD 作者及贡献者所有；本项目自有代码版权归羊跳跳作者所有。
