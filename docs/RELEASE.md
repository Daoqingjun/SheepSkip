# 发布流程

面向维护者。一次完整发布包含：定版本 → 构建验证 → 提交打 tag → 创建 Release → 同步自有更新通道。

## 一、发布前检查

- [ ] `app/build.gradle.kts` 的 `versionCode` 大于上一个已发布版本（否则系统按同版本重装，无障碍服务不重建）
- [ ] `versionName` 与 `versionCode` 的日期段一致
- [ ] 单元测试通过：`./gradlew :app:testDebugUnitTest`
- [ ] Release 构建通过：`./gradlew :app:assembleRelease`
- [ ] lint 无新增致命项：`./gradlew :app:lintVitalRelease`
- [ ] 真机覆盖安装后核对版本号、无障碍绑定与本地数据是否保留
- [ ] 工作区无未提交改动（`git status` 干净）

## 二、版本号

| 字段 | 规则 | 读取来源 |
|---|---|---|
| `versionName` | `2.4.YYMMDD.月内流水`，流水号**按月重置**、换月归零重计 | `app/build.gradle.kts` |
| `versionCode` | `yyyymmddNN`，独立日序，必须大于已交付版本 | `app/build.gradle.kts` |

流水号只在换月时重置，**换主线（2.3 → 2.4）不重置为 1**：2.4 首版沿当月既有进度取 `.100`。
`versionCode` 与流水号无关，按构建当天的日序独立递增。

文档和测试不维护“当前版本号”副本。构建版本从 Gradle 配置读取；更新通道的版本与简版说明从
`update/sheepskip_update.json` 读取，并在构建时生成应用内发布信息。开发候选版允许领先更新通道，
正式发布时再让清单与最终 APK 的元数据一致。详细日志保留 `update/sheepskip-changelog.txt` 原文，
最新标题须与清单版本一致；简版与详版不要求逐字相同，历史正文不随开发构建改写。
这两个公开发布信息文件须随源码保留；`update/` 中其余个人部署文件继续忽略。

## 二之二、仓库对象格式（SHA-256）

本仓库初始化时指定了 `git init --object-format=sha256`，**树上所有对象哈希都是 64 位**，
与 GitHub 默认的 SHA-1 仓库不同。这一点必须全链路统一，不能一半按 SHA-1 处理：

| 场景 | 影响 | 正确做法 |
|---|---|---|
| GitHub contents API | 报 `malformed blob SHA` | 改用 `git ls-tree` / `git cat-file`，或 raw 地址 |
| 第三方脚本按 40 位解析提交哈希 | 截断或误判 | 一律用 `git rev-parse` 取完整哈希 |
| 比较远端与本地 | 长度不同容易被当成“不一致” | 直接比对完整哈希字符串 |
| Release 的 Source code (zip/tar.gz) | 与对象格式无关，GitHub 自行打包 | 照常作为对应源码提供 |

```bash
git rev-parse HEAD                       # 64 位，不是 40 位
git ls-tree -r --name-only origin/main   # 列远端树，不依赖 contents API
git cat-file -p HEAD:docs/RELEASE.md     # 读某提交下的文件
```

> **不要为了兼容某个工具改回 SHA-1。** 换对象格式等于重写全部历史哈希，
> 已发布的 tag 与提交号全部失效，GPL 的源码追溯也会断掉。

## 三、签名

签名材料**不随仓库分发**，只保存在维护者本地。
`app/build.gradle.kts` 从 Gradle 属性读取密码，属性缺失时自动跳过签名配置，
贡献者仍可正常构建（用默认调试密钥）。

签名体系于 2026-12-10 完成迁移：换用独立的 `sheepskip-v2.jks`（RSA 4096），
并通过 APK Signature Scheme v3.1 的轮换链让历史用户免卸载升级。

本机配置（写入 `~/.gradle/gradle.properties`，在仓库之外）：

```properties
SHEEPSKIP_STORE_PASSWORD=***
SHEEPSKIP_KEY_PASSWORD=***
```

首次在新机器上发布时，把签名材料从备份介质拷回 `keystore/` 目录。三件套缺一不可：

| 文件 | 作用 | 丢失后果 |
|---|---|---|
| `sheepskip-v2.jks` | 当前发布证书（RSA 4096，SHA-256 `b051516a…8f2a`） | 无法签出新版 |
| `sheepskip-release-legacy-debug.jks` | 旧证书，仅用于生成 v3.1 轮换链 | 13+ 设备无法覆盖安装 |
| `lineage.bin` | 旧→新的签名轮换证明 | 同上，且**不可重建** |

**lineage.bin 一经发布不可替换。** 它记录了旧证书到新证书的信任链，丢失或更换意味着
所有历史用户必须卸载重装、本地开关与记录全部丢失。必须离线多份备份。

签名材料永不进仓库（`.gitignore` 已排除 `*.jks`、`*.keystore`、`keystore/lineage.bin`）。

## 三之二、签名轮换（每次发布必做）

Gradle 只签 v2/v3，**不含 lineage**。直接发布 `assembleRelease` 的产物，Android 13+
会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。发布前必须补签：

```bash
update/sign-lineage.sh \
  app/build/outputs/apk/release/app-release.apk \
  dist/sheepskip-signed.apk
```

脚本用新证书签 v2/v3，再用 `--next-signer` 加旧证书与 `--lineage` 写入轮换链。
补签后按系统版本分级验证：

- Android 7.0–12：验证块仍是旧证书，可直接覆盖
- Android 13+：新证书 + lineage 证明，同样可直接覆盖

校验签名：

```bash
$ANDROID_HOME/build-tools/35.0.0/apksigner verify --print-certs -v dist/sheepskip-signed.apk \
  | grep -E "Verified using|SHA-256"
```

预期看到 `Verified using v2 scheme: true`、`v3 scheme: true`、`v3.1` 轮换信息。

> **调试包与发布包同证书。** `debug` 构建也指向 `sheepskip-v2.jks`（不带 lineage），
> 因为设备上的包已记录新证书，v3.1 轮换是单向的，回退到旧 debug key 会装不上。

> **换证书必须同步应用内的自校验常量。** `app/src/main/java/com/sheepskip/app/data/SignatureCheck.kt`
> 的 `OFFICIAL_CERT_SHA256` 必须与发布证书一致，否则正式包会把自己的服务拦掉。


## 四、构建发布包

```bash
./gradlew :app:assembleRelease --console=plain
```

产物：`app/build/outputs/apk/release/app-release.apk`（arm64-v8a）。

**这个产物还不能直接发布**——Gradle 没有写入 lineage，必须先跑「三之二」的补签脚本。
补签后再记录体积与哈希：

```bash
ls -l dist/sheepskip-signed.apk
sha256sum dist/sheepskip-signed.apk
```

## 五、同步源码到 GitHub

代码与二进制分开：**仓库只放源码**，APK、签名材料、本机部署配置一律不进仓库
（`.gitignore` 已覆盖 `*.apk`、`*.jks`、`keystore/lineage.bin`、`local.properties`、
`dist/`、`logz*/`、`_bak/`）。`update/` 只放行版本清单与更新日志两份**公开文本**，
其余个人部署文件继续忽略。

### 提交前检查

```bash
# 1) 先看远端有没有别人（或网页端）改过的东西
git fetch origin
git log --oneline HEAD..origin/main

# 2) 扫敏感信息：内网地址、私钥、签名密码
git diff origin/main...HEAD | grep -nE "192\.168\.|PRIVATE KEY|SHEEPSKIP_(STORE|KEY)_PASSWORD=.{6,}"

# 3) 确认没有二进制或证书被跟踪
git ls-files | grep -iE "\.(apk|aab|jks|keystore)$|lineage\.bin"
```

三条命令都必须是空输出（第三条允许出现 `gradle.properties`，但里面只能有构建参数，
签名密码放在 `~/.gradle/gradle.properties`，在仓库之外）。

### 提交与推送

远端可能因网页编辑而领先，**不要强推**，先变基保持线性历史：

```bash
git add -A
git commit -F - <<'EOF'
feat: 一句话概括本批改动

分组列出：改了什么、为什么、验收方式
EOF

git pull --rebase origin main    # 有远端更新时
git push origin main
```

提交信息按模块分组（局部关闭 / 签名校验 / 默认范围 / 发布信息），不要写成
"update" 或 "修复若干问题"——GPL 要求对应源码可追溯，提交历史就是追溯依据。

### 推送后核验

```bash
git ls-remote origin main            # 远端 HEAD 应与本地 git rev-parse HEAD 相同
git ls-tree -r --name-only origin/main | grep -E "^update/|ScopedServiceController"
git status --short                   # 工作区应干净
```

> **本仓库是 SHA256 对象格式**（`git init --object-format=sha256`）。
> GitHub 的 contents API 会因 64 位 blob 哈希报 `malformed blob SHA`，
> 核验请走 `git ls-tree` 或 raw 地址，不要据此判断推送失败。

## 五之二、打 tag

tag 必须指向**构建该 APK 时所用的那个提交**，否则 GPL 要求的「对应源码」与实际二进制不符。

```bash
VERSION_NAME="$(python -c 'import json; print(json.load(open("app/build/outputs/apk/release/output-metadata.json", encoding="utf-8"))["elements"][0]["versionName"])')"
git tag -a "v$VERSION_NAME" -m "羊跳跳 $VERSION_NAME"
git push origin "v$VERSION_NAME"
```

只同步代码而不发布二进制时，**不打 tag、不建 Release**，避免 tag 指向一个没有对应产物的版本。

## 六、创建 GitHub Release

在仓库 Releases 页面新建，或在命令行用 API：

- **Tag**：`v${VERSION_NAME}`（从最终 APK 的 `output-metadata.json` 读取）
- **标题**：`羊跳跳 ${VERSION_NAME}`
- **正文**：用户可见的更新说明，只写实际改动，不写开发过程
- **附件**：补签后的 APK 重命名为 `SheepSkip-${VERSION_NAME}.apk` 后上传
- **正文**：用户可见的更新说明，末尾附安装包大小与 SHA-256，便于下载后核对
- **源码**：GitHub 会为 tag 自动生成 `Source code (zip/tar.gz)`，保留即可

上传后回读附件校验，确认公开下载到的字节与本地一致：

```bash
curl -L -o check.apk \
  "https://github.com/<owner>/<repo>/releases/download/v${VERSION_NAME}/SheepSkip-${VERSION_NAME}.apk"
sha256sum check.apk dist/sheepskip-signed.apk
```

> 国内直连 Release 附件常被限速甚至中断，可套 `https://gh-proxy.com/<原始 URL>` 中转后
> 再比对哈希；哈希一致即证明中转未改动内容。

## 七、GPL-3.0 合规检查

发布二进制时必须同时提供完整对应源码，以下任一项即可满足：

- Release 的 tag 指向构建该 APK 的提交（推荐，源码随 tag 永久可获取）
- 或在 Release 附件中额外上传该提交的源码压缩包

每次发布前确认：

- [ ] tag 指向的提交能独立构建出同一 APK（工作区无未提交改动）
- [ ] 仓库根目录 `LICENSE` 存在且为 GPL-3.0 全文
- [ ] `docs/UPSTREAM.md` 中的上游版本与提交号与实际内联代码一致
- [ ] `app/src/main/assets/open_source/` 下第三方许可证全文齐全
- [ ] 应用内「设置 → 声明 → 开源声明」可离线阅读上述文本
- [ ] 若本次升级了 GKD 上游，同步更新 `docs/UPSTREAM.md` 的版本、提交号与修改说明

## 八、同步自有更新通道

应用内置的更新检查指向维护者自建地址（`UpdateChecker.DEFAULT_UPDATE_URL`），
与 GitHub Release 相互独立。若本次需要推送更新提示：

1. 把 APK 上传到更新服务器
2. 更新版本清单 JSON（版本号、下载地址、更新说明）
3. 在应用内手动触发一次检查，确认能读到新版本且不误报

更新清单里的版本号必须与 `versionCode` 一致，否则客户端会判定为「已是最新」。

## 八之二、同步 wiki

项目 wiki 的内容源放在 `docs/wiki/`，**文件名即页面名**（`Home.md` → 首页，`常见问题.md` → 常见问题）。
应用内「常见问题」页（`app/src/main/java/com/sheepskip/app/ui/pages/FaqPage.kt`）改动后，
同步更新这里的 Markdown，避免两处说法分叉。

GitHub wiki 是独立的 git 仓库（`SheepSkip.wiki.git`），且**必须先由网页创建第一个页面**才会初始化；
未初始化时 push 会报 `Repository not found`，这是正常现象，不是权限问题。

初始化之后：

```bash
git clone https://github.com/Daoqingjun/SheepSkip.wiki.git
cp docs/wiki/*.md SheepSkip.wiki/
cd SheepSkip.wiki
git add -A
git commit -m "wiki: 同步内置常见问题"
git push origin master
```

wiki 页面链接用 `[[页面名]]`；对外链直接写完整 URL。

## 九、回滚

APK 出问题时：

1. 在 Releases 中把问题版本标记为 pre-release 或删除附件
2. 保留 tag 与源码不动（已分发的二进制对应的源码必须继续可获取）
3. 修复后发布更高的 `versionCode`，不要复用旧版本号

已安装用户的降级只能靠卸载重装，因此宁可多测一轮，也不要发出需要回滚的版本。
