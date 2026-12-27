# Eta v4.0.3 历史安装包与校验

> **本目录的两个 APK 来自 `f38dfbad1`，仍使用 Room v39，未包含本分支的 v40 升级修复。** 如果覆盖安装后已经闪退，请保留应用和数据，等待使用原签名的修复包。请勿将这里的旧包作为修复版安装，也不要卸载应用或清除存储。参见[数据库升级说明](../docs/FORK_HOOKS.md#修复-403-覆盖安装后无法启动)。

下列文件、散列和验证结果仅对应 `f38dfbad1` 的历史构建。

Android 14 或以上，ARM64。保留官方版本号 4.0.3 与 versionCode 2026122601。

| 安装包 | 应用 ID | 状态 |
| --- | --- | --- |
| [Debug](Eta-v4.0.3-debug.apk) | `io.github.mangi.eta.debug` | 本机调试证书，已通过 APK v2 验签，可与正式版共存 |
| [Release](Eta-v4.0.3-release-unsigned.apk) | `io.github.mangi.eta` | 官方 R8 压缩与资源收缩，未签名，签名后才能安装 |

**已有正式版数据时，请先备份。** 覆盖安装要求同一应用 ID、兼容的签名和不低于已安装版本的版本号。使用原安装包的签名密钥，切勿为了绕过签名冲突卸载旧应用。Debug 运行在独立数据目录，不能用它验证正式包原地升级。此调试证书的 SHA-256 为 `8bec10538c9b858aa363629a02365fde99a860e5aeeb0086a39d49d40d5fb636`。

## 核对下载文件

在本目录执行以下命令。SHA-256 校验对象为本次提交的原文件。给 Release 签名后散列会改变。

```sh
sha256sum -c SHA256SUMS
zipalign -c -P 16 4 Eta-v4.0.3-debug.apk
zipalign -c -P 16 4 Eta-v4.0.3-release-unsigned.apk
apksigner verify --verbose --print-certs Eta-v4.0.3-debug.apk
```

| 文件 | 字节数 | SHA-256 |
| --- | ---: | --- |
| Debug | 38,318,700 | `aadd02d9eac9d891b2f2694633018ae8d586e50e926317a13f28f5c546c5b329` |
| Release 未签名 | 10,483,375 | `bbdf54e8ba08bea95a89a6df085d32e1e58336856d8b244ec5fe3ea043ca07b0` |

## 正式签名

可在项目根目录用原发布密钥重新编译。官方脚本读取环境变量或本地 `local.properties` 中的 `ETA_RELEASE_STORE_FILE`、`ETA_RELEASE_STORE_PASSWORD`、`ETA_RELEASE_KEY_ALIAS`、`ETA_RELEASE_KEY_PASSWORD`。请在本地保管密钥和密码。

也可以在本目录使用 Android SDK Build Tools 对已对齐的 Release 签名。设置密钥路径与别名后，按提示输入密码。

```sh
apksigner sign --ks "$ETA_RELEASE_STORE_FILE" --ks-key-alias "$ETA_RELEASE_KEY_ALIAS" \
  --out Eta-v4.0.3-signed.apk Eta-v4.0.3-release-unsigned.apk
apksigner verify --verbose --print-certs Eta-v4.0.3-signed.apk
zipalign -c -P 16 4 Eta-v4.0.3-signed.apk
```

## 历史构建验证

- Debug、Release 各运行 3028 个单元测试，均含 142 个 POSIX 用例，零失败、零错误、零跳过。构建与复验命令见[二开说明](../docs/FORK_HOOKS.md)。
- 在打包后的 Manifest、DEX 和资源表中核对后台同步服务的绑定权限、记忆后端、四个 Mind 工具、OpenViking 接口及已移除的旧入口。七份提示词预设逐字节匹配源码。
- 两包的 ZIP 完整性、4 字节对齐和 16 KiB 页对齐通过。每包 7 个 ARM64 共享库的 ELF 可加载段均满足 16 KiB 对齐。另用一次性证书签署 Release 副本并验签，原包、签名副本的应用内容一致。临时证书和签名副本不随包提供。
- 联调使用本地 OpenViking 0.6.0、HTTPS 反向代理和测试账号。存储、鉴权、会话和队列使用实际服务，嵌入、重排、语言模型与规划器为模拟响应。联调验证客户端与服务的读写和检索协议，不代表生产模型的召回质量。
- 未连接生产实例，未在真机上做覆盖安装。建议用备份设备验证本机机型的权限、通知和系统集成。
