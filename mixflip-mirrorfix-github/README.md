# 哈基米镜头修复（MIX Flip 后置 2× 系统级镜像与全软件适配）

作者：哈基米汉堡  
目标机型：Xiaomi MIX Flip（`2405CPX3DC` / `ruyi`）  
适配系统：`Xiaomi/ruyi/ruyi:16/BP2A.250605.031.A3/OS3.0.306.0.WNICNXM:user/release-keys`

## 一、核心原理（纯 HAL / MIVI 方案，无需 LSPosed）

所有修改均以只读 `mount --bind` 运行，不刷写任何系统分区，支持一键恢复原厂；开机自动生效模块自带系统指纹与双重 SHA-256 校验，未来系统 OTA 升级后会自动跳过保护。

| # | 目标文件 | 作用 |
|---|---|---|
| 1 | `/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin` | 翻转 OV60A40 全部 15 条 `0x3820` 寄存器并同步修正 14 模式 CFA 排列与 CRC32，从硬件底层修复 2× 预览/成片镜像与偏色 |
| 2 | `/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so` | 仅修改 `MiSwFlipPlugin::isEnabled()` 1 条指令（4 字节，`0x21f8: cset w19, ne -> mov w19, wzr`），禁用 MIVI 软件水平翻转，解决小米自带相机合盖 1×/2× 成片镜像翻转问题 |
| 3 | `/odm/lib64/hw/com.qti.chi.override.so` | 将 `ruyi.xml` 中供全部第三方 App 使用的 `MultiCamera3Part`（ID `0`）改为直连背面物理 2× 长焦，保持小米自带相机 `MultiCamera`（ID `4`）双摄不动 |
| 4 | `/odm/lib64/camera/libchxlogicalcameratable.so` | 修正 1 字节角色映射，保持物理 2×（Device `3`）的 `role=20` 不被覆盖，确保小米自带相机正常 |
| 5 | `/odm/etc/camera/mihal_overlap/proj_overlap_config.json` | 清空 `CHI__THIRDPARTY_FEATURE_BY_ACTIVITY` 中对微信扫一扫 `BaseScanUI` 强制限定多摄 `RealTimeMCX` 的特例，解决微信扫一扫黑屏 |

## 二、从源码包重建 APK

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
   - 自行从源码包重建时，脚本会自动生成一份新的本地测试签名密钥；如果手机上已安装过本作者发布的 APK，**覆盖安装会提示签名不一致（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），请先卸载旧版再安装重建版**。

## 三、独立复核全部二进制补丁

源码包已包含 5 个原厂基线文件备份，可在离线环境独立逐字节复现并比对 `controller/assets/backend.sh` 内置 SHA-256：

```powershell
# 复现 OV60A40 传感器补丁 (456372 B)
python make_trial_candidate.py --cfa

# 复现 chi.override.so / libchxlogicalcameratable.so / com.xiaomi.plugin.swflip.so 补丁（需安装 capstone）
python make_route_candidate.py
```

## 四、免责声明

本工具仅供个人硬件改装后的自用学习与研究，不涉及网络请求或用户隐私采集；使用本工具产生的一切风险由使用者自行承担。
