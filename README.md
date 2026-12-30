# 拾刻 ShiKe V1.4 · 极简本地录音与离线降噪工具

![拾刻 ShiKe V1.4 横版总览](docs/images/shike-hero-banner.png)

**拾刻（ShiKe，包名 `com.shike.rec`）** 是一款面向 Android 9–15（API 28–35，`arm64-v8a`）的极简本地音频记录与离线降噪工具。完全免费开源，无广告、无内购、无任何联网权限。

- **项目主页**：[https://github.com/dashunow/shike-rec](https://github.com/dashunow/shike-rec)
- **安装包下载**：前往 [Releases](https://github.com/dashunow/shike-rec/releases) 下载 `ShiKe-V1.4.apk`

---

## 设计初衷

日常开长会很容易走神，尤其是 ADHD 或高频会议人群，听着听着脑子一断片，散会还要整理几千字的会议纪要，大多只能靠录音转文字补救。但实际用下来总有几个避不开的问题：

- **摆设备太刻意，当面掏手机也尴尬**：会议桌上摆支录音笔，对面多少会有防备；临时被叫过去口头交代几句工作，等拿出手机解锁、翻出录音软件再点开始，前两句重点往往已经讲完了。
- **录音底噪大，转文字错字连篇**：手机放口袋或会议桌边角时，空调风声、键盘敲击声和远场弱音混在一起，直接丢给转写工具识别准确率会掉一大截。
- **硬件和会员成本没必要**：现在搜开会录音，到处都在推销几百块的外接磁吸录音卡，或者要求开通软件年费并强制同步云端——涉及工作保密的沟通内容其实并不适合上传第三方服务器。

**拾刻 ShiKe** 直接复用手机自带的物理按键与双麦克风：**黑屏下双击音量上键即可静音微震开录**，录完可在本地点一次离线 AI 精修把杂音洗干净，再分享给你平时用的转写工具出纪要；同时从代码与清单层彻底移除联网权限，所有音频只留在手机本地。

---

## 核心特性与架构

![拾刻 ShiKe 核心工作流与本地隐私架构](docs/images/shike-workflow-bento.png)

### 1. 多入口无感盲录（无需亮屏解锁）
- **物理按键与组合键盲操（V1.2 新增组合键）**：默认支持**双击音量上键**直接开始或结束录音；在「设置 → 物理按键快捷」中可切换为**音量上键 + 电源键**、**音量下键 + 电源键**、**音量上键 + 音量下键**（推荐无系统冲突）以及长按/双击音量键，并支持自定义组合键判定窗口（`400ms` / `600ms` / `900ms`）。电源组合键同时兼容直接 `KEYCODE_POWER` 与系统亮/灭屏广播（`ACTION_SCREEN_ON/OFF`）防重复触发，指尖轻震一下确认，不弹窗、不发提示音。
- **系统级快捷入口与状态栏指示（V1.4 新增）**：支持下拉控制中心「**快速记录**」磁贴，以及桌面长按应用图标呼出的「**一键记录**」快捷方式；录音期间在系统顶部状态栏即时显示专属单色录音图标（静音无弹窗），停止后立即清除。
- **克制的无障碍服务**：按键监听服务硬编码 `canRetrieveWindowContent="false"`，仅监听物理音量键与电源组合键事件，不读取任何屏幕内容。

### 2. 远场拾音 + C++ 实时降噪 + 离线 AI 精修
- **原生 C/C++ 实时声学引擎（`libshike_audio.so`）**：内置 **WebRTC NS / AGC**、二阶高通滤波与 **Xiph RNNoise**，提供 `强降噪`（默认）、`标准`、`轻降噪`、`原声` 四档，以及 `自适应`、`远场会议`（广角拾音防吞弱音）、`近场` 三种拾音模式，支持最高 48kHz 双麦高音质采样（输出 M4A / WAV）。
- **本地 DeepFilterNet 离线精修**：「设置与列表 → 列表」内置声波进度条试听，点击「**精修**」即可在本地离线运行神经网络进一步剥离空调声与底噪，自动另存为 `*_精修` 文件（保留原始录音不覆盖），随后一键「**分享**」给任意转写工具生成纪要。
- **列表试听「无线/有线耳机 · 听筒 · 扬声器」智能路由（V1.4 升级）**：默认遵循**有耳机用耳机、无耳机用听筒**的隐私播放策略（无线蓝牙 A2DP / LE Audio 耳机保持宽带高音质输出，不占用通话模式）；支持「耳机 ⇄ 听筒 ⇄ 扬声器」一键切换（耳机/听筒为素雅灰态，扬声器外放为朱砂红高亮警示）、蓝牙耳机热插拔自动切换及断开即刻暂停防外放。单次打开应用期间保持手动声道选择，重启应用自动恢复智能默认。

### 3. 代码层零联网硬锁与纯本地存储
- **构建期剔除全部网络权限**：应用本身不申请联网权限，并在 `AndroidManifest.xml` 中显式配置 `tools:node="remove"` 强制剥离 `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`，从系统清单层彻底阻断联网能力。
- **断网全可用，关闭云备份**：飞行模式或完全无网环境下，实时降噪、离线 AI 精修、列表管理与内置法务声明均可完整使用；同步关闭系统自动云备份（`android:allowBackup="false"` 及 `data_extraction_rules.xml`）。

### 4. 暖白瓷界面、实体圆钮图标与 4/4 环境体检
- **一体暖白瓷直触设计**：主屏采用 `1 : 2.08` 暖白瓷竖向胶囊（`PorcelainCapsuleView`），轻触胶囊本身即录即停，没有刺眼的红色大按钮，亮屏摆在会议桌上也自然克制；底部单行快选 `强降噪 · 高音质 · M4A · 自适应`。
- **暖白瓷实体圆钮图标（Adaptive Icon）**：桌面图标采用一体雕瓷圆钮与居中刻槽声纹设计，完整适配圆形、超椭圆等 Android 自适应图标形态及系统单色主题图标（Monochrome）。
- **4/4 环境体检长会保活**：「设置与列表 → 设置 → 环境体检」集中检查 `麦克风`、`通知`、`音量键`、`后台白名单` 四项状态，点击未就绪项可直达对应系统设置，保障两三小时的长会稳定不断录。

---

## 首次安装设置（Android 9–15）

1. **首次启动确认**：安装并打开拾刻，离线阅读并同意《用户协议》与《本地隐私与权限说明》（未完成确认前，后台快捷触发会默认拦截保护）。
2. **解除侧载无障碍限制（Android 13–15）**：直接安装 APK 后，若系统在开启音量键服务时提示“受限设置”，请前往「**系统设置 → 应用管理 → 拾刻 → 右上角菜单 → 允许受限设置**」（也可在应用内「环境体检 → 系统权限设置」直接跳转）。
3. **点亮 4/4 环境体检**：在「设置与列表 → 设置 → 环境体检」依次开启麦克风、通知、「拾刻快捷按键」无障碍服务，并设为电池无限制后台白名单，之后即可黑屏双击音量上键盲录。

---

## 本地构建与验证

- **构建规格**：`applicationId = "com.shike.rec"`，`versionCode = 6`，`versionName = "1.4"`，`minSdk = 28`，`targetSdk = 35`，ABI 仅保留 `arm64-v8a`（原生 `.so` 与 APK 均已适配 Android 15 `16 KB` 页面对齐）。
- **环境依赖**：JDK 17、Android SDK 35、NDK `26.3.11579264`、CMake `3.22.1`。
- **测试、Lint 与打包命令**：
  ```bash
  ./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease --stacktrace
  ```
- **正式版签名（可选）**：在项目根目录放置未入库的 `keystore.properties`，或传入环境变量 `SHIKE_KEYSTORE_FILE`、`SHIKE_KEYSTORE_PASS`、`SHIKE_KEY_ALIAS`、`SHIKE_KEY_PASS`。

---

## 赞赏与支持

拾刻 ShiKe 完全免费开源，无广告、无内购、也无任何会员订阅。如果它正好帮你在长会或日常沟通中省下不少整理纪要的时间，欢迎通过下方微信赞赏码请作者喝杯咖啡：

<img src="docs/images/wechat-sponsor-qr.jpg" width="260" alt="AtMeta 智拓 赞赏码" />

---

## 版权与开源许可

- **本项目许可**：Copyright © 2026 DashuNOW，基于 [Apache License, Version 2.0](LICENSE) 开源发布。
- **第三方开源组件致谢**：
  - **Xiph RNNoise**（含内嵌 KissFFT）— BSD 3-Clause License（Copyright © Mozilla / Jean-Marc Valin / Xiph.Org Foundation / Mark Borgerding）
  - **WebRTC Audio Processing (NS & AGC)** — BSD 3-Clause License（Copyright © 2011 The WebRTC project authors）
  - **AndroidDeepFilterNet & DeepFilterNet** — Apache License 2.0（Kaleyra Video） / Apache-2.0 & MIT Dual License（Hendrik Schröter / Rikorose）
  - **AndroidX & Material Components for Android** — Apache License 2.0（Copyright The Android Open Source Project）
- 完整第三方版权与许可证原文内置于 [`app/src/main/res/raw/legal_open_source_notices.txt`](app/src/main/res/raw/legal_open_source_notices.txt)，支持在应用内「关于与合规」完全离线查阅。
