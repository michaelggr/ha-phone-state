# HA Phone State

零待机耗电的 LSPosed 模块：仅在系统广播屏幕/电量变化时，把手机或平板状态上报到 Home Assistant。提供 Phone / Pad 两个变体，并内置设置页从 GitHub Releases 检查更新与一键下载安装。

## 功能

- 作用域仅需勾选 **系统界面**（`com.android.systemui`）
- 广播主动查询：`am broadcast -a com.wb.haphonestate.QUERY` 或 HA Companion 的 `command_broadcast_intent`
- 充电功率与预计充满时间：优先读取系统自带的 `bms/time_to_full_now`，读不到时回退到电流估算
- 设置页：显示当前版本、检查 GitHub 最新 Release、下载匹配变体 APK 并调起安装

## 安装

1. 从 [Releases](../../releases/latest) 下载对应变体：
   - 手机：`HA-Phone-State-Phone-v*.apk`（包名 `com.wb.haphonestate`）
   - 平板：`HA-Phone-State-Pad-v*.apk`（包名 `com.wb.haphonestate.pad`）
2. 安装后在 LSPosed 中启用模块，作用域只勾选「系统界面」，重启 SystemUI。
3. 之后打开「HA Phone State 设置」或 LSPosed 模块页点「打开」，点「检查更新」即可升级。

## 发版流程

修改 `VERSION` 里的版本号（如 `1.10` → `1.11`）并推送 `main`，GitHub Actions 会自动构建两个变体并创建/更新对应 `vX.Y` Release。签名密钥通过仓库 Secret `KEYSTORE_B64` 提供，保证升级覆盖安装签名一致。

## 本地构建

```bash
# 需要 Android SDK（android.jar + build-tools）与 JDK 8+
# 可选环境变量：HA_SDK / HA_BT / HA_ANDROID_JAR / KEYSTORE / KS_PASS / KEY_PASS / KS_ALIAS / OUT / VERSION
KEYSTORE=/path/to/variants.jks bash scripts/build_variants.sh
```
