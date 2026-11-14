# TVLink 电视助手

在安卓手机上通过局域网 adb 给电视装 APK、当遥控器用，不用开电脑。

## 功能
- 连接：局域网扫描 5555 端口 / 手动输入 IP；记住连过的电视；首次连接时在电视上点「允许」（勾选「一律允许」后以后免确认）
- 安装：在任何 App 里「分享」APK →「安装到电视」，或遥控页右上角 + 选文件；显示传输进度，装完可一键在电视上打开
- 遥控：方向键（按住连发）、OK / 主页 / 返回 / 菜单（支持长按）、音量、静音、媒体键、电源；手机音量键直接调电视音量
- 文字输入（v0.3）：电视上选中输入框时，手机自动弹出键盘，打的字实时同步到电视，支持中文
- 电视画面（v0.2）：手机上实时显示电视画面，直接点、滑、多指操作；电视是横屏时手机自动横屏全屏；流畅 / 标准 / 高清三档

- 后台断开：App 一进后台就正常断开连接（避免手机系统冻结 App 后电视端残留半死连接、拒绝新连接），回到前台自动重连，遥控器页面不跳转；连接中途掉线也会自动重连
- 诊断日志（仅诊断版）：右上角 ⋮ →「导出诊断日志」，把手机端连接日志（每一步握手都带时间）和电视最近的系统日志打成一个文本文件分享出去

## 工作原理
- 手机端用 [dadb](https://github.com/mobile-dev-inc/dadb)（纯 Kotlin adb 客户端）直连电视的 adbd
- 按键走 `injector` 模块：连接时把一个 5KB 的 dex 推到电视 `/data/local/tmp`，用 `app_process` 以 shell 身份常驻，
  手机通过 stdin 发命令，它直接调用 `InputManager.injectInputEvent`，省掉 `input keyevent` 每次启动 VM 的延迟
- injector 起不来时自动退回 `input keyevent`（标题栏显示「兼容模式」）
- 电视画面用官方 scrcpy-server v5.0.1（未修改，assets/scrcpy-server.jar，许可见 assets/NOTICE-scrcpy.txt）：
  推到电视后以 forward 隧道连 `localabstract:scrcpy_<scid>`，先开视频 socket 再开控制 socket；
  手机端用 MediaCodec 硬解 H.264，触摸按 32 字节的 inject-touch 消息发回。协议必须和 server 版本完全一致
- 兼容 Android 7 以前的电视（如小米电视 4A）：老 adbd 握手时不带 `features`，原版 dadb 会直接报错，
  所以 dadb 2.0.0 以源码形式放在 `app/src/main/java/dadb`（Apache 2.0）并修了三处（搜 "TVLink patch"）：
  缺 `features` 不报错；消息校验和只算实际发送的字节（老 adbd 会校验，错了直接断开整个连接）；
  4KB 小包时流写入的字节计数；close 之后不再自动重连（否则断线后残留的线程会悄悄重新连上电视，
  卡住老电视单线程的 adbd，新连接一直握手不上）；握手阶段单独超时，并在真正等待电视授权时回调。`app/src/test/java/dadb/OldAdbdCompatTest.kt` 按老 adbd 的规则校验发出的每个包；
  老电视不支持 `cmd package install`，安装改走「推送 + pm install」

- 文字输入靠 `ime` 模块「TVLink 远程输入」（约 13KB，打包在 App 里，连接时自动装到电视上）：
  连接期间把电视输入法切成它（断开时切回原来的）。它在电视上监听 `localabstract:tvlink_ime`（只接受 adb shell / root 的连接），
  输入框获得焦点时通知手机，手机打的字用 InputConnection 直接写入，不走模拟按键，所以中文可用，也不会被电视自带输入法拦截。
  手机异常断开时，它 15 秒后自己切回电视原来的输入法

## 构建
```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
默认构建不带诊断日志。需要排查问题时，打带「导出诊断日志」的诊断版（版本号带 `-diag`，可直接覆盖安装）：
```bash
./gradlew assembleDiag
adb install -r app/build/outputs/apk/diag/app-diag.apk
```
需要 JDK 17、Android SDK（platforms;android-36、build-tools;35.0.0）。`local.properties` 里写 `sdk.dir`。

## 后续计划
- 已装应用列表 / 卸载 / 查看 logcat
