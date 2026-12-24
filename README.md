# 菜摊菜牌

面向菜市场摊位的 Android TV 电子菜牌。电视显示菜价和家常菜谱，摊主可用遥控器改价，也可用同一局域网内的手机扫码编辑。应用支持图片与视频轮播。

## 安装和使用

- 「管理 → 播放诊断与流畅版」可查看本次运行中的播放情况。旧系统支持显示解码器及近期掉帧统计。选中视频可另存最高 720p 的流畅版，占一个轮播位置，生成后请勾选需要播放的版本。
- 「管理 → 菜价展示与翻页」可以分别设置分栏、全屏的排序，选择快速、标准或慢速换页。全屏底栏按文字宽度每组最多展示 4 样。星号标记在售主推。
- 遥控器在首页用左右键选按钮，多页时用上下键翻价。手动翻页后停留 15 秒再自动轮播。可用菜单键打开管理。
- 「管理 → 遥控器改价」可以输入价格，也可以按 1 角或 1 元微调。已发布的菜单保存后会更新顾客屏，并返回原菜品。首次使用请先核价发布，核价时可按上下键滚动。
- 菜价文件部分损坏时先核对找回的草稿，确认后再上屏。恢复完整备份前请核对当前内容，若另一人已修改数据，刷新后再恢复。

- 从 [Gitee 发行版](https://gitee.com/xiaohang_hw/market-board/releases) 或 [GitHub Releases](https://github.com/XiaoHang9527/market-board/releases/latest) 下载 market-board-tv.apk。已安装正式版的电视可通过「管理 → 检查更新」升级。从 v0.17.49 起，电视优先通过 Gitee 更新，失败时自动切换到 GitHub。支持断点续传的下载源可接续未完成的下载。运行中的菜牌会在后台下载并校验后续新版。看到「管理 → 更新已就绪」时可直接从本机开始安装。
- 电视与手机接入同一局域网，在电视「管理 → 手机改价」打开二维码。可把手机编辑页存为书签，继续改价、设置售罄、主推菜和今日菜谱。补货后可点「恢复全部在售」，核对后一起保存。
- 手机编辑页可上传 JPG、PNG、WebP 图片和 MP4、MOV 等视频。新素材仅入库。在「轮播列表」勾选并保存后选择播放。可只播图片，也可和视频混播。单张图片可持续展示，多张图片每张显示 8 秒。
- 电视也可从「管理 → 轮播列表 → 扫描本地文件夹」选取本机或系统可读取的外接存储文件夹，勾选图片或视频并导入。应用会记住所选文件夹，再次扫描会跳过已导入的同一文件。
- 电视首页可以切换菜谱和上传内容。点「全屏」放大播放区域，顶部保留标题、连接状态和时间，并显示菜价更新时间。底部白底轮播菜价，金额和单位完整保留。点「退出全屏」切回分栏。分栏和全屏首页都可在两秒内连按两次返回退出应用。
- 图片每张最多 20 MB。视频可上传长片，接收原片和转换文件时需要足够的电视空间。轮播库合计 1536 MB，最多保存 12 个文件。手机区分正在发送、电视正在转码和已入库，并支持取消。断线后先查询状态，原片未收齐时从头重传。满足设备、编码和时间戳条件的 MP4 可直接入库，其余视频由电视转换，默认高清优先（最高 1080p）。旧电视卡顿时，上传前可选择流畅优先（最高 720p）。转换时可查看进度、分辨率和重试阶段。实际输出取决于原片和电视的编解码能力。验证新版转码时需要重新上传原片。
- 手机页「备份与恢复」可以下载轻量的菜价 JSON，也可以用完整 ZIP 一起迁移菜价、菜谱、图片、视频及轮播设置。

## 构建

准备 JDK 17、Android SDK Platform 35 和 Android SDK Build-Tools 35.0.0。通过 Android Studio 配置 SDK，或设置 JAVA_HOME 和 ANDROID_HOME。Gradle Wrapper 使用 8.11.1，首次构建会下载依赖。

Windows PowerShell

~~~powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
~~~

macOS 或 Linux

~~~sh
sh ./gradlew :app:assembleDebug :app:lintDebug
~~~

调试包位于 app/build/outputs/apk/debug/app-debug.apk。覆盖安装正式版需要相同的签名证书。自行构建正式包时，通过本机环境变量提供 MARKET_BOARD_SIGNING_STORE、MARKET_BOARD_SIGNING_PASSWORD、MARKET_BOARD_SIGNING_ALIAS 和 MARKET_BOARD_SIGNING_KEY_PASSWORD，再运行 :app:assembleRelease。签名凭据应留在本机。

如果需要改用自己的在线更新服务，可用 Gradle 参数 -PUPDATE_MANIFEST_URL=https://example.org/update.json 指定更新清单。正式更新仍会校验安装包长度、SHA-256、包名和签名。双站发布时将同一份 update.json 放入 Gitee main 根目录及两个发行版，并在相同标签下上传同一份 market-board-tv.apk。清单中的 apkUrl 保留 GitHub 版本地址以兼容旧版，新版会优先请求 Gitee 同标签附件。

## Android 6 播放诊断

Android 7 以下默认对 H.264 优先使用软件解码。MarketBoardVideo 日志记录实际解码器、视频规格和累计掉帧。诊断构建可用 -PLEGACY_PREFER_SOFTWARE_AVC=false 对比系统默认解码顺序。

## 源码结构

- app/src/main/java 包含电视界面、菜价数据、手机编辑服务、媒体转码和在线更新。
- app/src/main/assets 包含手机编辑页脚本、菜谱配图和旧 Android 更新所需的公开根证书。
- tools/tests 包含菜价和媒体库的回归检查。Windows 上可用已构建的调试包、Android SDK Platform-Tools、已连接的 Android 设备以及一条本地 MP4 运行媒体库测试。

~~~powershell
.\tools\test-stores.ps1 -Device '<设备序列号>' -SampleVideo '<样片路径>' -VideoOnly
~~~
