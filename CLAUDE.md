# CLAUDE.md — 给下一台机器上的 Claude

> 先读 `AGENTS.md`（硬性规则：每次改动必须递增版本号、提交前跑五个检查、等 CI 绿）。
> 然后按顺序读 `docs/PROGRESS.md` → `docs/DEVELOPMENT.md` → `docs/ARCHITECTURE.md` → `docs/PTP-FEASIBILITY.md`。
> 本文件只记录那些文档里**没有**、在 2026-12 真机调试中踩出来的经验。
> **回复用户一律用简体中文。**

## 1. 项目一句话

安卓手机当索尼相机（A7M4）外接监视器：输入源有三种，HDMI 采集卡（UVC）、索尼 Type-C PTP
（电脑遥控模式，可拿 S-Log3）、手机系统相机（测试用）。之后统一走 GLES2 渲染，提供 LUT、
峰值、斑马、网格、伪色、波形、矢量、直方图。Kotlin，UI 全部用代码构建，无 XML 布局。

## 2. 当前状态（2026-12-28）

- 远端：<https://github.com/divercode/phone-monitor>（public）
- `main` = v1.0.1（v1.0.0 首个正式版 + 本文件更新；代码同 v1.0.0）。PR #1（v0.12 曝光工具/相机控制）、
  PR #2（v0.13 照片导入）都已合并，`feat/v0.12-*`、`feat/v0.13-*` 两个远程分支已无未合并内容。
- 发布：GitHub Release `v1.0.0`（正式包 `PhoneMonitor-v1.0.0.apk`，手动发布）；`apk-latest` 是 CI 每次
  构建自动覆盖的测试包（`app-debug.apk`）。发正式版要手动打 tag + 建 Release，CI 不会做。
- 新增模块（v0.13）：`ptp/PhotoReceiver`（拍照后从 0xFFFFC001 收照片）、`photo/`（`PhotoImporter`
  写相册 PhoneMonitor、`LutApplier` CPU 套 LUT、`JpegExif` 搬 EXIF）、`ptp/LiveViewQuality`（0xD26A 画质）。
- 真机已验证：A7M4 直连 REDMI K90 Ultra（Android 17）取景、照片导入、画质切换、照片→视频拨档；
  vivo V2507A 直连识别不到相机（原因未定），经扩展坞可取景。
- **未验证**：UVC 采集卡、实际总延迟、改 ISO/快门/白平衡、RAW/HEIF/连拍导入、自动降画质。
- 已知问题：左侧相机面板遮住状态栏文字；切换输入源后彩条比例沿用旧源；静态彩条下示波器可能空白。

### A7M4 PTP 的坑（真机确认）
- **不要用标准 GetDevicePropValue(0x1015)**：相机不回错误码而是 STALL 端点，之后全部「USB 写入失败」。
  索尼属性一律从 0x9209 读。
- **0xD25A 平时必须为 0**（听机身）。写 1（听电脑）会让照片/视频切换和模式拨盘失效，只能临时切换。
  v0.12.4 照 libgphoto2 在握手后写 1，v0.13.2 已改成握手后写 0（`SonyPtpSession.setPcPriority(false)`），
  需要电脑优先才能改的参数由 `SonyCameraController` 临时切到 1、改完切回。**不要再照 libgphoto2 改回去。**
- 改光圈这类要等镜头动作的参数，写完不能马上读回（60ms 太早会误判没生效、多发一次步进）。
- 0xD215 没到 0x8000 以上时不能读 0xFFFFC001；拍完照相机可能 6 秒以上不出取景，不是断流。
- vivo「相册」会弹窗申请访问相机，要点取消；vivo 会过滤应用日志，查 PTP 优先用小米手机。

## 3. 渲染层约定（改 `gl/` 前必读）

- 片元着色器里的 `uv` 是**图像坐标（y 向下，左上角为 0,0）**。网格、峰值、斑马、示波器、
  触摸坐标换算都按这个约定。
- SurfaceTexture 的变换矩阵按 GL 约定（y 向上），所以 `sampleScene()` 里先把 y 翻成 `1 - uv.y`
  再乘 `uTexMatrix`。**不要改四边形的纹理坐标，也不要去掉这次翻转**，否则所有输入源一起倒过来。
- 系统相机：Camera2 → SurfaceTexture 的矩阵**已经包含传感器旋转**，画面已转正到手机自然方向（竖屏）。
  渲染层只需按屏幕旋转反转：`quarterTurns = (4 - displayRotation) % 4`。不要再按 SENSOR_ORIENTATION
  旋转，也不要镜像（后置摄像头）。宽高比按 `quarterTurns + contentQuarterTurns` 的奇偶决定是否互换宽高。
- 纹理单元：0 = OES 画面，1 = LUT，2 = 伪色表；**上传或新建纹理一律先切到单元 3**
  （`UPLOAD_TEXTURE_UNIT`）。之前把 2D 纹理绑到 0/2 号单元上，导致伪色整屏一个颜色。
- 横屏手机高度只有约 360dp，三个示波器竖排放不下。`MainActivity.arrangeScopes()`
  会在放不下时自动改成横排，新增 HUD 面板时注意高度预算。

## 4. 本地开发环境（Windows）

需要：JDK 17、Android SDK（platform 34、build-tools 34）、Gradle 8.11.1、git、Python 3。

**交接 U 盘里已经带了整套环境**：`phone-monitor-handoff\toolchain\android-toolchain.zip`（约 2.6 GB，
包含 jdk\jdk17、sdk、gradle\gradle-8.11.1、gradle-home；gradle-home 里有完整依赖缓存，可以离线构建）。
1. 解压到纯英文路径，例如 `E:\android-toolchain`
2. `powershell -ExecutionPolicy Bypass -File toolchain\setup-env.ps1 -Root E:\android-toolchain`
   （设置当前用户的 JAVA_HOME / ANDROID_HOME / GRADLE_USER_HOME，并把 PATH 加上 jdk、gradle、adb）
3. 重开终端，`java -version`、`gradle --version`、`adb version` 验证
git 和 Python 没有打包，新机器需要自己装。

- **仓库路径含中文时本地单测全部 ClassNotFoundException**。做法是在纯 ASCII 目录维护一份副本，
  只同步源码后再构建：
  ```bash
  W=/e/android-toolchain/work/phone-monitor        # 任意 ASCII 路径
  cp -rf app/src/. $W/app/src/ && cp -f app/build.gradle.kts $W/app/
  cd $W && JAVA_HOME=... ANDROID_HOME=... GRADLE_USER_HOME=... gradle --offline assembleDebug testDebugUnitTest
  ```
  （安全检查会拦截 `rm -rf`，所以用 `cp` 覆盖；分支切换导致删除文件时，要手动删除副本里的对应文件。）
- Windows 自带的 `python`/`python3` 是应用商店的占位程序，用不了，要用真正的 Python 3 跑 `.tools/*.py`。
  上一台机器用的是 `E:/DSH/resources/runtime/primary-runtime/dependencies/python/python.exe`（自带 numpy、Pillow）。
- Git Bash 会改写 `/sdcard/...` 这类路径：adb 命令前加 `export MSYS_NO_PATHCONV=1`。
- **adb push 到含中文的手机路径会失败**（报 "Is a directory"），手机上的目录和文件名请用 ASCII。
- 本机 git 没配置身份时，提交用：
  `git -c user.name="PhoneMonitor Builder" -c user.email="noreply@users.noreply.github.com" commit ...`
- 拉取/推送（SSH 密钥在 `.tools/keys/`，已在 .gitignore 中，**不要提交**）。新克隆的仓库先配一次，
  之后直接 `git pull` / `git push`：
  ```bash
  git remote add origin git@github.com:divercode/phone-monitor.git
  git config core.sshCommand "ssh -i .tools/keys/phonemonitor_ed25519 -o UserKnownHostsFile=.tools/keys/known_hosts -o IdentitiesOnly=yes"
  git fetch origin && git branch -u origin/main main
  ```
- CI 只在 **push 到 main** 和 **PR** 时运行；只推功能分支不会触发，`wait_actions.py` 会等不到。
  所以改动走「分支 → 推送 → 开 PR → 等 CI 绿 → 合并」。
- 等 CI：`python .tools/wait_actions.py <sha> 900`（约 2 分钟）。

## 5. 真机调试（手机的坑）

- 现有两台测试机：**REDMI K90 Ultra**（Android 17，A7M4 直连 PTP 正常，查 PTP 日志首选）和
  **vivo V2507A**（直连识别不到相机，原因未定，经扩展坞可以取景；会过滤应用日志）。下面多数是 vivo 的坑。

- 用无线调试：手机「开发者选项 → 无线调试」，`adb pair IP:端口 配对码`，之后用 `adb mdns services`
  查端口再 `adb connect`。**手机锁屏后连接会断**，调试期间请让用户保持亮屏。
- **vivo 会拦截所有 `adb install`**（`INSTALL_FAILED_ABORTED: User rejected permissions`），
  而且直接失败、手机上不弹确认。可行的办法：
  ```bash
  adb push app-debug.apk /sdcard/Download/phone-monitor-debug.apk
  adb shell am start -a android.intent.action.VIEW -t application/vnd.android.package-archive \
      -d file:///sdcard/Download/phone-monitor-debug.apk
  ```
  然后请用户在手机上点「安装」。被卡住的 `adb install` 进程会锁住 APK 文件，导致下一次
  Gradle `packageDebug` 失败，记得结束这个进程。
- 签名：本地 debug 包和 CI 包签名不同，互相覆盖安装会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。
  先备份设置再卸载：
  `adb exec-out run-as com.phonemonitor.monitor tar cf - shared_prefs files > prefs.tar`，
  装好后 push 回 `/data/local/tmp/p.tar`，再执行 `run-as ... tar xf /data/local/tmp/p.tar`，
  最后 `pm grant com.phonemonitor.monitor android.permission.CAMERA`。
  上次的备份在本次打包的 `backups/prefs-backup-2.tar`。
- 截图：`adb exec-out screencap -p > x.png`。横屏坐标是 2800×1260；底栏按钮 y≈1120，
  按钮 x 依次为：峰值 482、斑马 745、网格 1015、直方图 1300、伪色 1585、波形 1851、矢量 2121、低延迟 2405。
  顶栏：LUT 2307,140；设置 2475,140；隐藏 HUD 2643,140。

## 6. LUT 资源

- `lut/`（已在 .gitignore 中，**不入库**）：
  - `lut/*.cube`：索尼官方 LUT 原件（版权归 Sony，内置副本在 `app/src/main/assets/luts/`，见 SOURCE.txt）。
  - `lut/日系小清新/`：19 个日系高调 LUT。其中原创 5 款 × 709/S-Log3 两版，由 `原创-高调/jp_luts.py`
    生成，S-Log3 转换已用索尼 LUT 校准中灰；另外 9 个下载自 editor-hub.com（CC0/可商用）。
    详见目录里的 `说明.txt`。手机上的副本在 `/sdcard/Download/JP_LUT/`。
- 未经授权，不要把第三方 LUT 提交到公开仓库。

## 7. 下一步（按优先级）

1. 验完相机控制（ISO/快门/白平衡、视频→照片拨档），修左侧面板遮挡；再做视频导入套 LUT。
   失败时收集 `adb logcat -s PtpProbe PtpCameraSource PhotoImporter`。
2. 新改动走分支 + PR，CI 绿再合并到 main；main 上的 CI 会更新 `apk-latest`。
3. CI 签名：PR 构建和 main 构建用的 keystore 不同，而且 PR 构建也会覆盖 `apk-latest`，需要修 workflow。
4. 有条件时测 UVC 采集卡；按 `docs/BUILD-CHECKLIST.md` 第 9 节逐项验收。
