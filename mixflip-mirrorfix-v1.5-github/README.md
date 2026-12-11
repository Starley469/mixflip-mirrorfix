# 哈基米镜头修复 v1.5（MIX Flip 后置 2× 跨系统动态适配版）

作者：哈基米汉堡  
目标机型：Xiaomi MIX Flip（`2405CPX3DC` / `ruyi`）  
已适配固件：HyperOS 3（Android 16 / `OS3.0.306.0.WNICNXM`）与 HyperOS 4（Android 17 / `OS4.0.2.0.XNICNXM`），支持后续跨版本语义动态适配与安全降级  
兼容 Root 框架：**Magisk 30 / 31.1+、SukiSU、KernelSU、APatch**（纯 HAL/MIVI 方案，**零依赖 LSPosed / Zygisk**）

## 一、核心原理（动态解析 + 纯 HAL/MIVI 只读挂载）

所有修改均以只读 `mount --bind` 运行，不刷写任何系统分区，随时可一键恢复原厂。v1.4 起不再硬编码单一系统指纹与固定文件偏移，改为由 `DynamicPatcher.java` 现场读取手机当前 `/odm` 原厂文件动态生成补丁，并将当前指纹与 5 组原厂/补丁双 SHA-256 写入 `/data/adb/hmx-mirrorfix/manifest.env`。

| # | 目标文件 | 动态解析机制 | 跨系统 OTA / 澎湃 4 行为 |
|---|---|---|---|
| 1 | `/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin` | 解析 QTI Chromatix 头表与引用表，动态翻转全部 `0x3820` bit2 + 全部模式 CFA + 重算 CRC32 | 保留新系统传感器调教参数，自动适配 |
| 2 | `/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so` | 解析 ELF64 `.dynsym` 定位 `MiSwFlipPlugin::isEnabled`，按 `ADRP+ADD` 跟踪 `xiaomi.flip.enabled` 后唯一 `cset` 改 `mov wN, wzr` | 偏移变化时自动重定位 |
| 3 | `/odm/lib64/hw/com.qti.chi.override.so` | ELF64 语义解析：唯一定位 `MultiCamera3Part + MultiCameraFoldSwitch` 块，实证 `WidePhysicalCam + TelePhysicalCam` 静态表，寄存器无关动态修补 6 条指令 | 自动兼容 HyperOS 3 / HyperOS 4 重编译变化；如未来结构大改未通过全部 6 处校验则安全拦截绝不盲打 |
| 4 | `/odm/lib64/camera/libchxlogicalcameratable.so` | 按 `(2,0),(1,1),(3,20),(4,60)` 特征锚点窗口唯一匹配 `(0,64) -> (0,20)` | 偏移变化时自动重定位 |
| 5 | `/odm/etc/camera/mihal_overlap/proj_overlap_config.json` | 增量清空 `CHI__THIRDPARTY_FEATURE_BY_ACTIVITY` 并通过 `org.json` 校验 | 完整保留新系统其余配置项 |

## 二、多 Root 框架与开机双阶段保护

- **Magisk 31.1+ / SukiSU / KernelSU / APatch**：
  - `ControlActivity` 自动多路径探测 `su`，优先 `su -mm`，不支持 `-mm` 时自动回退普通 `su`；
  - `backend.sh` 与开机脚本自带 PID 1 全局挂载命名空间检测，若被隔离自动通过 `nsenter -t 1 -m` 切入全局命名空间；
  - 针对 Magisk 31.1+ / SukiSU / KSU 取消 Root 弹窗的特性，授权失败时会给出明确的「超级用户」手动授权引导。
- **双阶段开机模块（`/data/adb/modules/hmx_mirrorfix/`）**：
  - `post-fs-data.sh`：早期在 `camera.provider` 启动前核验机型 + 指纹 + 双 SHA-256 后挂载；
  - `service.sh`：开机完成后轻量巡检，防止 Magisk 31+ / SukiSU / KSU 的 OverlayFS 盖住早期单文件 `mount --bind`，如被覆盖自动补挂并平滑重启相机服务；
  - 系统一旦 OTA 升级，指纹或原厂哈希变化会**自动静默跳过保护**，开机后进入 App 重新点击开启即可完成新系统适配。

## 三、从源码包重建 APK

1. 如尚未准备本地 Android 构建工具链（JDK 21 / Android Platform 35 / Build Tools 35），先执行：
   ```powershell
   python setup_tools.py
   ```
2. 构建控制 App：
   ```powershell
   python build_controller.py
   ```
   产物输出为 `controller/MirrorFix.apk`，构建结束会打印签名证书 SHA-256 指纹。
3. **签名与覆盖安装提示**：
   - 出于安全规范，源码包**不包含**发布签名私钥 `controller/local-signing.p12`。
   - 自行从源码包重建时，脚本会自动生成一份新的本地测试签名密钥；如手机上已安装本作者发布的 APK，覆盖安装需先卸载旧版。

## 四、免责声明

本工具仅供个人硬件改装后的自用学习与研究，不涉及网络请求或用户隐私采集；使用本工具产生的一切风险由使用者自行承担。
