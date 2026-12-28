# 发版规则（重要）

**每次更新都必须递增版本号**，规则固定如下：

| 字段 | 规则 |
|---|---|
| `versionCode` | 每次发版 **+1**（整数，Play/系统用它判断新旧） |
| `versionName` | 语义化版本 `主.次.修`：功能更新 +0.1.0，修复 +0.0.1 |

位置：`app/build.gradle.kts` 的 `defaultConfig`。改完必须同步：
1. App 内「设置」面板底部的版本号会自动读取 `BuildConfig`，无需另改
2. README 的「当前版本」小节
3. 本轮变更写进提交信息（`feat:` / `fix:` / `ui:` 前缀）

## 推荐流程

```powershell
# 自动递增（默认 patch+1；功能更新用 --minor，重大版本用 --major）
python .tools\bump_version.py
python .tools\bump_version.py --minor

# 然后照常推送，CI 会自动构建并把 APK 发到 apk-latest Release
python .tools\push_to_github.py --repo git@github.com:divercode/phone-monitor.git
```

## 历史版本

| versionName | versionCode | 内容 |
|---|---|---|
| 1.0.1 | 28 | CLAUDE.md 更新到 v1.0 现状：发布方式（v1.0.0 正式 Release / apk-latest 测试包）、v0.13 新模块、0xD25A 平时为 0 不要照 libgphoto2 改回、CI 触发条件、git remote 配置、两台测试机；无代码改动（当前） |
| 1.0.0 | 27 | 首个正式版。内容同 v0.13.2：A7M4 Type-C PTP 取景真机可用、拍照自动导入并套 LUT、监看画质可调、机身拨盘切换正常 |
| 0.13.2 | 26 | 修复连接后机身的照片/视频切换和模式拨盘失效：不再长期设为电脑优先（0xD25A 平时为 0 = 听机身，只在改拨盘控制的参数时临时切换）；改光圈等待镜头动作后再确认，不再多跳一档 |
| 0.13.1 | 25 | 拍照后相机停取景超过 6 秒时不再误判断流重连（断流判定改为 12 秒，收到照片后重新计时） |
| 0.13.0 | 24 | 索尼 PTP 新增**拍照自动导入**（照片经 USB 传到相册 PhoneMonitor，原文件一份，可另存一份套当前 LUT 的 JPEG，保留 EXIF；RAW 只存原文件）与**监看画质**选项（自动 / 高 1024 宽 / 标准 640 宽，自动模式跟不上 30fps 时降档） |
| 0.12.5 | 23 | 真机（A7M4 + REDMI K90 Ultra）首次跑通 PTP 取景（1024×680 约 30fps）。去掉握手后用标准 GetDevicePropValue(0x1015) 读 0xD221：A7M4 会直接 STALL 端点，导致后续命令全部“USB 写入失败”；读属性时的传输异常不再吞掉 |
| 0.12.4 | 22 | PTP 协议对照 libgphoto2 / Linux 内核修正：握手后写 PC 优先模式 0xD25A=1；SDIO_GetExtDeviceInfo 重试到拿到数据（最多 20 次）并解析协议版本；v2 旧机身属性可写判断按 GetSet 最高位；取景 0x2009 等 50ms、0x200F 等 20ms，断流判定改按时间（6s）；传输层丢弃事务 ID 不符的迟到数据容器；中断复位改用 SET_INTERFACE（原 CLEAR_FEATURE 控制包不复位主机侧数据切换位） |
| 0.12.3 | 21 | CLAUDE.md：开发环境（JDK/SDK/Gradle + 离线依赖缓存）已随交接 U 盘打包，补充解压与 `setup-env.ps1` 配置步骤；无代码改动 |
| 0.12.2 | 20 | 新增 `CLAUDE.md` 换机交接文档（渲染约定、Windows 本地构建、vivo 真机调试、LUT 资源、下一步），无代码改动 |
| 0.12.1 | 19 | 真机（系统相机）调试修复：所有输入源画面上下颠倒（采样前 y 翻转）、系统相机旋转/镜像/宽高比改按屏幕旋转、伪色整屏单色（上传纹理改用独立单元 3）、横屏放不下时示波器自动横排、系统相机权限检查 |
| 0.12.0 | 18 | 曝光工具：伪色（IRE / S-Log3 档位两种刻度 + 图例）、波形示波器（亮度 / RGB 分量 / RGB 叠加）、矢量示波器（75% 色靶 + 肤色线）、RGB 直方图，示波器可测 LUT 前/后、后台线程统计；索尼 PTP 相机控制：录像开关、ISO/快门/光圈/曝光补偿/白平衡读取与调节（绝对值写入，失败自动退回步进）、电量与录制状态显示、单击画面触摸对焦；单测 26→49 例 |
| 0.11.0 | 17 | PTP 取流优化与修复：取帧/解码双线程流水线、Bitmap 与缓冲复用、直接读入免拷贝、传输中断后 USB 复位+排空、事件端点排空；修复拒绝权限后重插不再询问、诊断后恢复取流时旧线程复活；HUD 显示 USB/解码耗时；插入电脑遥控模式索尼相机自动拉起并切 PTP；直方图读回错帧 |
| 0.10.1 | 16 | PTP 传输层抽象 BulkPipe；新增模拟索尼相机单测（握手顺序、150KB 取景帧、ZLP、残留会话、CloseSession），单测 12→21 例 |
| 0.10.0 | 15 | 索尼 Type-C PTP 实时取景输入（GetObject 0xFFFFC002 → JPEG → SurfaceTexture，复用全部 LUT/叠加）；输入源三选一；PTP 传输支持大数据阶段；诊断试取一帧 |
| 0.9.1 | 14 | PTP 诊断增强：事务 ID 从 0 开始、异常时 CloseSession 防卡死、打印 USB 拓扑 + 响应码解释、设备忙重试 |
| 0.9.0 | 13 | 新增 Type-C PTP 协议诊断（OpenSession/GetDeviceInfo/SDIO 握手/0xD221），为 M4.2 取流铺路 |
| 0.8.3 | 12 | 系统相机全画幅 4:3（防裁剪）+ 显示旋转后分辨率；Activity 改 sensorLandscape（自动横屏、不竖屏） |
| 0.8.2 | 11 | CI 固定 debug 签名密钥（缓存 keystore），修复"签名不同无法覆盖安装" |
| 0.8.1 | 10 | 修复系统相机预览左右镜像（渲染层增加 uMirror 水平翻转） |
| 0.8.0 | 9 | 新增「系统相机测试源」可选输入 + 预览旋转处理 |
| 0.7.1 | 8 | 开发交接文档：PROGRESS / DEVELOPMENT / AGENTS |
| 0.7.0 | 7 | 内置 8 个索尼官方 Look LUT（只读不可删）；LUT 显示名友好化 |
| 0.6.0 | 6 | 移除自研内置 LUT；内置通道保留给官方 LUT |
| 0.5.0 | 5 | 内置 4 个 LUT（只读不可删）+ 用户 LUT 导入/删除 |
| 0.4.0 | 4 | 桌面图标 + HUD/设置界面重做 |
| 0.3.0 | 3 | 移除无 Log 的相机 UVC 输入；延迟优化（未压缩优先、低延迟模式） |
| 0.2.0 | 2 | 相机 Type-C UVC（USB Streaming）支持、分辨率协商、CI 发布 APK |
| 0.1.0 | 1 | 首个可用版本：UVC 预览 + LUT + 峰值/斑马/网格/直方图 |
