# 开发进度快照（交接给另一台开发机 / DSH）

> 更新时间：2026-12-28 · 版本 **v1.0.1**（versionCode 28）
> 仓库：<https://github.com/divercode/phone-monitor>（public，默认分支 `main`）
> 最近 CI：构建 + 单测通过，APK 自动发布到 Release `apk-latest`

## 1. 项目一句话

安卓手机当索尼微单（A7M4）外接监视器：HDMI 采集卡（UVC）实时预览 + 3D LUT 套用 +
峰值对焦/斑马纹/构图网格/直方图。定位是 Monitor+ 的开源精简替代，只做监看，不做相机控制。

## 2. 已完成功能（M1）

| 功能 | 状态 | 说明 |
|---|---|---|
| UVC 采集卡预览 | ✅ | `CameraHelper`（UVCAndroid 1.0.13）→ SurfaceTexture → GL OES，零拷贝 |
| 3D LUT 套用 | ✅ | `.cube` 解析 + 2D 图集打包 + GLSL 三线性；数值验证误差 0.0020 |
| 内置索尼 LUT | ✅ | 8 个索尼官方 Look LUT（S-Log3/S-Gamut3(Cine)→709 的 Warm/Cool/TealOR/Vintage）只读不可删 |
| 用户 LUT 导入/删除 | ✅ | 导入到 `filesDir/luts`，可删除；删除当前使用的会自动关闭 LUT |
| 峰值对焦 / 斑马纹 | ✅ | 阈值可调 |
| 构图网格 / 安全框 | ✅ | 三分线 + 中心十字 + 10% 安全框 |
| 直方图 | ✅ | 亮度 / RGB 三通道；256×144 离屏渲染 + glReadPixels，后台线程统计 |
| 伪色 | ✅ v0.12 | 256×1 查找表纹理；刻度二选一：IRE（显示画面）/ S-Log3 档位（原始信号，18% 中灰 = 0 档，≥92 IRE 判削波）；左下角图例 |
| 波形示波器 | ✅ v0.12 | 亮度 / RGB 分量并排 / RGB 叠加，0~100 IRE 刻度 |
| 矢量示波器 | ✅ v0.12 | Rec.709 Cb/Cr 分布，75% 彩条色靶 + 肤色线 |
| 示波器测量点 | ✅ v0.12 | 可选 LUT 前（原始 Log）或 LUT 后（显示画面） |
| **索尼 PTP 相机控制** | 🧪 v0.12 | `ptp/SonyCameraController`：0x9209 读全部属性（每 500ms），0x9205 写绝对值、被拒时 0x9207 步进；录像键 0xD2C8；触摸对焦 0xD2DC（640×480 坐标）+ 半按 0xD2C1；左侧面板显示 REC/ISO/快门/光圈/曝光补偿/白平衡/电量。**未真机验证** |
| 变形宽银幕 | ✅ | ×1.33 / ×2.0 |
| 测试图案 | ✅ | 无采集卡时彩条，用于管线自检 |
| 系统相机测试源 | ✅ 真机 | Camera2 预览 → 同一套 GL 渲染。v0.12.1 真机（vivo，1920×1440 @45fps）验证：画面方向/宽高比正确、无镜像；SurfaceTexture 矩阵已含传感器旋转，渲染层只按屏幕旋转反转（sensorLandscape 翻转时跟随） |

> v0.12.1 真机修复：① 采样 SurfaceTexture 前把图像坐标 y 翻转（之前所有输入源都上下颠倒，系统相机靠“镜像+旋转”凑出来）；② 伪色整屏一个颜色——上传/建纹理固定用单元 3，不再把 2D 纹理混绑到 OES 单元 0 / 伪色单元 2；③ 横屏高度 ~360dp 放不下三个示波器竖排时自动改横排（之前矢量顶到顶栏、直方图被挤出屏幕）；④ 系统相机 attach 路径补权限检查。真机已验证：预览、峰值、斑马、网格、直方图、伪色、波形、矢量、三个示波器同时打开的横排布局、低延迟开关。
> v1.0.1：CLAUDE.md 更新到 v1.0 现状：发布方式（v1.0.0 正式 Release / apk-latest 测试包）、v0.13 新模块、0xD25A 平时为 0 不要照 libgphoto2 改回、CI 触发条件、git remote 配置、两台测试机；无代码改动。
> v1.0.0：首个正式版。内容同 v0.13.2：A7M4 Type-C PTP 取景真机可用、拍照自动导入并套 LUT、监看画质可调、机身拨盘切换正常。
> v0.13.2：修复连接后机身的照片/视频切换和模式拨盘失效：不再长期设为电脑优先（0xD25A 平时为 0 = 听机身，只在改拨盘控制的参数时临时切换）；改光圈等待镜头动作后再确认，不再多跳一档。
> v0.13.1：拍照后相机停取景超过 6 秒时不再误判断流重连（断流判定改为 12 秒，收到照片后重新计时）。照片导入已真机验证（A7M4 + REDMI K90 Ultra）：7008×4672 JPEG 20.8MB 传输约 0.75 秒、套 LUT 约 0.9 秒，EXIF 保留；RAW/HEIF/连拍未测。
> v0.13.0：索尼 PTP 新增**拍照自动导入**（照片经 USB 传到相册 PhoneMonitor，原文件一份，可另存一份套当前 LUT 的 JPEG，保留 EXIF；RAW 只存原文件）与**监看画质**选项（自动 / 高 1024 宽 / 标准 640 宽，自动模式跟不上 30fps 时降档）。实现：`ptp/PhotoReceiver`（0xD215 > 0x8000 时从 0xFFFFC001 边收边写文件，0xD222 改为电脑+相机）、`photo/`（CPU 三线性套 LUT、EXIF 搬运、MediaStore）、`ptp/LiveViewQuality`（0xD26A）。画质切换已在 A7M4 + REDMI 真机验证。
> v0.12.5：真机（A7M4 + REDMI K90 Ultra）首次跑通 PTP 取景（1024×680 约 30fps）。去掉握手后用标准 GetDevicePropValue(0x1015) 读 0xD221：A7M4 会直接 STALL 端点，导致后续命令全部“USB 写入失败”；读属性时的传输异常不再吞掉。相机控制：改光圈已生效，录像键与触摸对焦相机回 OK（效果待确认），ISO/快门/白平衡未测；已知问题：左侧相机面板遮住状态栏文字、改光圈后 60ms 读回过早导致多发一次步进；vivo V2507A 直连仍识别不到相机（原因未定），经扩展坞可取景：1024×576 约 31fps，期间相机有 2 次短暂断开重连（约 0.5 秒），应用能自动恢复；vivo「相册」会弹窗申请访问相机，应点取消。
> v0.12.4 PTP 协议修正（对照 libgphoto2 与 Linux usbfs）：① 握手 phase3 后写 0xD25A=1（PC 优先，相机听电脑而不是机身拨盘；被拒不影响取景）；② SDIO_GetExtDeviceInfo 回 OK 但无数据时继续重试（最多 20 次），数据开头 u16 为协议版本，v2 机身属性可写按 GetSet 最高位判断；③ 取景 0x2009 等 50ms、0x200F 等 20ms，连续失败 ≥60 次且 ≥6s 才重连；④ 传输层丢弃事务 ID 对不上的迟到数据容器，且不写进调用方缓冲；⑤ 中断后复位改用 `setInterface`（SET_INTERFACE 同时复位两侧 DATA0/1），原先直接发 CLEAR_FEATURE 控制包会让主机侧切换位错位丢首包。仍未真机验证。
| Type-C PTP 协议诊断 | ✅ | 设置里可跑：发现设备→权限→OpenSession→GetDeviceInfo→SDIO 握手→读全部属性(0x9209)→试取一帧，逐步显示响应码 |
| **索尼 Type-C PTP 实时取景** | 🧪 v0.11 | `ptp/PtpFrameSource`：取帧/解码双线程，GetObject(0xFFFFC002) → JPEG（复用 Bitmap）→ 画到 SurfaceTexture，渲染层零改动；自动重连 + 严格 CloseSession + 中断后 USB 复位；事件端点排空；状态栏显示 USB/解码耗时；插相机自动拉起并切 PTP。**未真机验证** |
| HUD / 设置界面 | ✅ | 状态灯 + 帧率 + 图标按钮 + 快捷开关条；v0.4 重做 |
| 桌面图标 | ✅ | 自适应/圆形/单色，程序化生成 |
| 低延迟模式 | ✅ | 未压缩格式优先 + `eglSwapInterval=0` |
| 帧率显示 | ✅ | 每 30 帧统计 |
| 插卡自动启动 | ✅ | `device_filter.xml` 匹配 USB Video Class |

## 3. 验证状态

| 项目 | 结论 | 证据 |
|---|---|---|
| 编译 | ✅ 通过 | GitHub Actions `assembleDebug` 成功 |
| 单元测试 | ✅ 49 例 | `testDebugUnitTest`（LUT 12 + 取景解析 5 + PTP 会话 9 + 伪色 7 + 示波器 5 + 属性解析/格式 4 + 相机控制 7） |
| 静态自检 | ✅ 全绿 | `.tools/check_*.py` + `verify_lut_math.py` |
| LUT 数学 | ✅ 误差 0.0020（8bit 量化极限） | `verify_lut_math.py` |
| 真机 UVC 采集 | ⏳ **未验证** | 本开发机无采集卡/手机 |
| 真机 USB 权限流程 | ⏳ 未验证 | 个别国产 ROM 可能拦截 |
| PTP 协议（模拟相机） | ✅ 通过 | `FakeSonyCamera` 按真实 USB 分包/ZLP/溢出语义；变异测试确认能抓到握手顺序错误 |
| 真机 PTP 相机控制 | ⏳ 未验证 | 设值路径按 libgphoto2 对 v3 机身的做法；模拟相机覆盖绝对值/步进回退/录像键/触摸对焦 |
| 真机 PTP 取景 | ✅ v0.12.5 | A7M4 + REDMI K90 Ultra（Android 17）直连：1024×680 约 30fps，USB 约 8ms、解码约 10ms，读到 331 个属性 |
| 实际延迟 | ⏳ 未实测 | 预期 60~110ms，优化后 40~60ms |
| APK 签名一致性 | ✅ 已修复 | v0.8.2 起 CI 缓存固定 debug keystore；旧版需卸载一次 |

## 4. 重要决策与已排除项

- **依赖**：`com.herohan:UVCAndroid:1.0.13`（Maven Central）。旧方案 `AndroidUSBCamera:2.3.6`
  依赖已下架的 `com.serenegiant:common:4.1.1`，必然解析失败，已弃用。
- **相机 Type-C UVC（USB Streaming）已移除**：索尼官方文档明确串流期间 Picture Profile 被禁用，
  没有 S-Log3，不符合目标。要 Type-C + Log 必须走 PTP（见路线图 M4）。
- **内置索尼 LUT 的版权**：文件头部为 `Copyright 2023 SONY`，已由项目所有者提供。
  仓库/Release 目前**公开**，即公开再分发；如无授权请把仓库设为 private 或撤下文件。
  详见 `app/src/main/assets/luts/SOURCE.txt` 与 README「LUT 管理」。

## 5. 下一步（按优先级）

1. **真机验证 PTP 取景与控制（v0.10~v0.12）**：控制失败时看 logcat 里 `PtpCameraSource` 的
   「设置 0x…：响应 0x…」「步进 … 被拒绝」日志；
   A7M4 设电脑遥控 → 输入源选索尼 Type-C PTP；
   失败时跑诊断并收集 `logcat -s PtpProbe PtpCameraSource`，按卡住的步骤调整握手。
2. **M4.3**：按真机日志调参（状态栏的 USB/解码耗时）；对焦框叠加（v3.00）；用 0xC203 事件驱动属性刷新（替代 500ms 轮询）。
3. 伪色色带自定义、波形可选区域、放大检焦/翻转/屏幕锁（「画面辅助」一组，未做）。
4. 真机验收：按 `docs/BUILD-CHECKLIST.md` 第 9 节逐项勾。
5. 可选：M2 录制/推流（监视画面录到手机）。

> PTP 协议细节（含全部 opcode/属性/句柄）已整理在 `docs/PTP-FEASIBILITY.md`。

## 6. 当前版本与发布

- `versionCode 28` / `versionName 1.0.1`
- 换机交接：根目录 `CLAUDE.md`（真机调试经验、本地环境坑、下一步）
- APK（公开直链，免登录）：
  `https://github.com/divercode/phone-monitor/releases/download/apk-latest/app-debug.apk`
- 发布流程见 `docs/DEVELOPMENT.md` 第 4 节
