# 羊跳跳 · SheepSkip

开屏广告，一跳即走。

羊跳跳借助 Android 无障碍服务识别并点击界面上的指定按钮，用于跳过应用开屏广告、信息流广告与部分重复操作。识别与点击都在本机完成，不截图、不上传。

> 羊跳跳不是 GKD 官方应用。规则执行层内联了 [GKD](https://github.com/gkd-kit/gkd) v1.13.2 的源码，按 GPL-3.0 开源。

## 快速上手

1. 安装后打开应用，按引导开启无障碍服务
2. 在「应用」页确认需要跳过的应用处于开启状态
3. 正常启动目标应用，命中规则时会自动点击并记录

## 文档

- [[常见问题]] —— 开不起来、跳不了、锁不住，按顺序排查
- [发布说明](https://github.com/Daoqingjun/SheepSkip/blob/main/docs/RELEASE.md) —— 版本号、签名与发布流程
- [上游说明](https://github.com/Daoqingjun/SheepSkip/blob/main/docs/UPSTREAM.md) —— 内联 GKD 的版本与改动
- [项目主页](https://github.com/Daoqingjun/SheepSkip)

## 环境要求

| 项 | 要求 |
|---|---|
| 运行 | Android 7.0（API 24）及以上，arm64-v8a |
| 规则 | 内置 GKD 原生格式订阅，随安装包发版 |

## 隐私

- 规则、开关与记录只保存在本机
- 联网仅用于获取规则订阅与版本更新，与识别、点击过程无关
- 支付页、验证码页与未知金融页会主动让路，不点击、不猜测
