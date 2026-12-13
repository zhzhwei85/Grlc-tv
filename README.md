# 脱岗TV（Grlc-tv）

脱岗TV 是一个面向 Android TV / Google TV 的平铺式电视桌面，中文界面，没有广告，不申请账号，所有设置都留在电视本机。

- 包名：`cn.grlctv.yn`
- 显示名：脱岗TV
- 作者：贡如拉姆
- 版本：`1.0.9` / `versionCode 10`
- 最低系统：Android 7.0（API 24），`targetSdkVersion 29`

## 功能

- 平铺桌面：应用卡片、侧边应用列表、遥控器方向键操作，界面间距与焦点语言参考 tvOS。
- 小组件：时钟、天气、正在播放、家庭控制等卡片，按电视型号显示可用项。
- 天气：内置中国与世界城市列表，可选城市与数据源。
- 壁纸与屏保：内置壁纸、手机照片、网络壁纸、视频壁纸与屏保，可设置轮换间隔与缓存上限。
- 局域网页面：手机或电脑与电视在同一网络时访问 `http://电视IP:8089`，可改设置、上传图片/视频、遥控与触屏操作、接收文件。
- DLNA：内置 MediaRenderer，手机/电脑上的兼容客户端可以把图片和视频推到电视上播放。
- 文件接收：目录由使用者在电视上选择并授权，网页可浏览目录、新建子目录、逐个上传文件（普通文件单文件上限 5 GB，壁纸图片/视频 400 MB），临时文件完成后才改名，不覆盖同名文件。

局域网服务默认只在应用前台运行，可手动开启「后台保持」。遥控、文件写入与 DLNA 默认关闭，需要逐个授权。服务不使用账号、token 或云服务；仅允许私网/回环客户端，并校验 Host 与同源 Origin。这些检查不是身份认证，请在可信网络中使用。

## 构建

需要 JDK 17、Android SDK（`build-tools/34.0.0`、`platforms/android-34`）。

Windows：

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

macOS / Linux：

```bash
./build.sh
```

产物为 `dist/grlc-tv.apk`（已签名，可直接 `adb install -r`）。

签名密钥不随仓库提供。请自己创建：

```bash
keytool -genkeypair -keystore .signing/local.keystore -alias grlc-local \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass android -keypass android -dname "CN=grlc-tv"
```

`build.ps1` / `build.sh` 支持以下环境变量：

| 变量 | 作用 |
|------|------|
| `GRLC_KEYSTORE` | 指定密钥库路径（默认 `.signing/local.keystore`） |
| `GRLC_KS_PASS` / `GRLC_KEY_PASS` | 密钥库 / 私钥口令（默认 `android`） |
| `GRLC_KEY_ALIAS` | 密钥别名（默认 `grlc-local`） |
| `GRLC_EXPECTED_CERT` | 只接受指定 SHA-256 的签名证书；留空则不校验 |
| `GRLC_GREETING` | 首页默认问候语（默认「你好」） |
| `ANDROID_SDK_ROOT` | Android SDK 路径 |

## 安装

```powershell
adb install -r dist\grlc-tv-1.0.9.apk
```

电视上开启 ADB 调试后，也可以在同一网络的电脑上执行。更新时使用 `-r` 覆盖安装，不需要卸载。

## 关于主屏幕

脱岗TV **不接管**电视/机顶盒的 HOME 键：应用没有声明 HOME 入口，安装后主页键仍由原厂桌面响应。这是有意为之——不同设备对 HOME 的处理差异很大，强行替换默认桌面可能与原厂桌面互相抢占，造成主页键失灵，严重时桌面无法启动、只能重刷系统。

保持原厂主屏幕不变，通过应用图标或侧边应用列表打开脱岗TV 即可。

## 安全边界

本项目只改自己的 APK，不修改电视的系统设置、系统应用或系统分区：

- 不做 `pm disable-user`、`set-home-activity`、`settings put`、`appops set`、`pm grant`；
- 不 `adb root`、`remount`、`reboot`、刷机；
- 安装、卸载、清数据都先征求设备主人的同意。

## 目录

| 路径 | 内容 |
|------|------|
| `src/cn/grlctv/yn/` | 全部 Java：桌面、小组件、壁纸、屏保、局域网设置、控制、文件与 DLNA 服务 |
| `res/drawable-nodpi/` | 壁纸、图标（`app_icon.webp` / `app_banner.webp`） |
| `res/raw/` | 作者信息、城市列表、时区、局域网页面 `lan_config.html` |
| `res/values/`、`res/xml/` | 字符串、样式、网络安全配置 |
| `dist/` | 已构建并签名的 APK |

## 公开版说明

本仓库是面向公众整理的版本：

- 「支持作者」页与局域网页面中的三张收款码已替换为占位图，不含任何真实收款码或支付隐私信息；
- 三张内置壁纸（沙溪、湿地、星空）与对应 Release APK 完全一致，源码可直接构建出相同显示效果；
- 不含本机设备清单、内部变更记录、备份归档、测试脚本与签名私钥；
- APK 由本仓库源码构建并签名，签名证书 SHA-256 为 `EAC59DFC390D56ADD17E4839D6F23C28BDB1CA4092EB329C1515E68E88B0DE8E`。

想启用赞赏页时，把自己的二维码图片放到 `res/drawable-nodpi/qr_wx_pay.png`、`qr_ali_pay.png`、`qr_wx_tip.png` 后重新构建即可。

## 说明

界面与交互参考 tvOS 的间距和焦点语言。应用名称与图标归各自所有者；本应用与 Google、Apple 或任何电视厂商无关。

[MIT License](LICENSE)
