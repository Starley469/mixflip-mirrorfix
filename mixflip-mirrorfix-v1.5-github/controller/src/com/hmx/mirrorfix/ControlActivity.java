package com.hmx.mirrorfix;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Process;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 哈基米镜头修复控制面板 v1.4
 * - 纯 HAL/MIVI 系统级方案，不依赖 LSPosed / Zygisk；
 * - 兼容 Magisk 30/31.1+、SukiSU、KernelSU、APatch（自动探测 su 与全局挂载命名空间）；
 * - 支持跨系统动态解析当前固件 /odm 原厂文件，OTA 或升级澎湃 4 后自动重算补丁或安全降级。
 */
public class ControlActivity extends Activity {
    private static final String[] SU_CANDIDATES = new String[]{
            "su",
            "/product/bin/su",
            "/system/bin/su",
            "/vendor/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/sbin/su"
    };

    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();
    private TextView statusTitle;
    private TextView statusDetail;
    private CheckBox persistCheck;
    private Button btnFull;
    private Button btnMirrorOnly;
    private Button btnDisable;
    private Button btnDiag;
    private boolean busy;

    // 缓存探测成功的 su 调用方式：[binPath, hasMmFlag("1"|"0")]
    private volatile String cachedSuBin;
    private volatile boolean cachedSuUseMm;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(16, 18, 22));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(44, 68, 44, 56);
        scroll.addView(root);

        root.addView(makeText("哈基米镜头修复", 28, Color.WHITE));
        root.addView(makeText("MIX Flip · 全软件跨系统动态适配 v1.5", 14, 0xff9aa3b2));

        // 状态卡片
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(36, 30, 36, 30);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.rgb(26, 30, 38));
        cardBg.setCornerRadius(28f);
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = 28;
        cardLp.bottomMargin = 24;
        root.addView(card, cardLp);

        statusTitle = makeText("正在检测 Root 与系统状态…", 20, 0xff7ee0a8);
        card.addView(statusTitle);
        statusDetail = makeText("正在探测 Magisk / SukiSU / KernelSU 环境与驱动挂载状态", 13, 0xffc6ccd6);
        card.addView(statusDetail);

        // 开机持久化选项（默认勾选）
        persistCheck = new CheckBox(this);
        persistCheck.setText("开机自动生效（支持 Magisk 31+ / SukiSU / KSU / APatch）");
        persistCheck.setTextColor(0xffe1e5ec);
        persistCheck.setTextSize(14);
        persistCheck.setChecked(true);
        LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(-1, -2);
        chkLp.bottomMargin = 24;
        root.addView(persistCheck, chkLp);

        btnFull = makeButton("开启全软件背面 2× + 镜像修复（推荐）", 0xff1f8f5f, Color.WHITE);
        btnFull.setOnClickListener(v -> runDynamicApply(true));
        root.addView(btnFull, buttonParams());

        btnMirrorOnly = makeButton("仅修 2× 镜像（恢复默认 1× 后摄）", 0xff2b579a, Color.WHITE);
        btnMirrorOnly.setOnClickListener(v -> runDynamicApply(false));
        root.addView(btnMirrorOnly, buttonParams());

        btnDisable = makeButton("完全恢复原厂配置（并停用开机生效）", 0xff3b414d, 0xffe6e9ef);
        btnDisable.setOnClickListener(v -> runDisable());
        root.addView(btnDisable, buttonParams());

        btnDiag = makeButton("导出当前固件诊断文件（新系统适配用）", 0xff252a34, 0xffb8c0ce);
        btnDiag.setOnClickListener(v -> runExportDiag());
        root.addView(btnDiag, buttonParams());

        TextView help = makeText(
                "功能说明：\n"
                + "• 「全软件背面 2× + 镜像修复」会在系统底层将默认后摄切至背面 2× 镜头，同时修复预览与成片的左右镜像与偏色，零依赖 LSPosed / Zygisk。\n"
                + "• 小米自带相机依然完整保留 1× 与 2× 切换，且已修复自带相机合盖 1×/2× 拍照成片出现镜像翻转的问题。\n"
                + "• v1.4 采用跨系统动态解析：直接读取手机当前固件原厂文件现场生成补丁；系统 OTA 或升级澎湃 4 后，开机模块会自动跳过保护，进入本软件重新点击开启即可自动适配（若新固件路由结构变化将安全拦截并允许降级使用）。\n\n"
                + "权限说明：\n"
                + "• 本软件无网络权限、不收集也不上传任何个人数据；仅调用本地 Root 权限（su）用于只读挂载相机配置补丁、重启相机服务及写入标准开机自启模块（支持 Magisk 30/31.1+、SukiSU、KernelSU、APatch）。\n"
                + "• 注意：Magisk 31.1+ 与 SukiSU / KernelSU 已取消弹窗请求 Root，请先在对应管理器的「超级用户」页面手动为本应用开启授权。\n\n"
                + "注意事项：\n"
                + "• 仅适配 Xiaomi MIX Flip（代号 ruyi），每次挂载与开机均严格核验机型、系统指纹与文件双重 SHA-256。\n"
                + "• 切换模式前请先退出所有正在使用相机的页面，切换过程最长约 20 秒。\n\n"
                + "免责声明：\n"
                + "• 本工具仅面向个人硬件改装后的自用学习与研究，不修改只读系统分区，随时可一键恢复原厂；使用本工具产生的一切风险由使用者自行承担。\n\n"
                + "作者：哈基米汉堡",
                13, 0xff8e96a4);
        LinearLayout.LayoutParams helpLp = new LinearLayout.LayoutParams(-1, -2);
        helpLp.topMargin = 24;
        root.addView(help, helpLp);

        setContentView(scroll);
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        work.shutdownNow();
        ioPool.shutdownNow();
        super.onDestroy();
    }

    private TextView makeText(String s, int sizeSp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        t.setPadding(0, 8, 0, 8);
        return t;
    }

    private Button makeButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(textColor);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setPadding(24, 28, 24, 28);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(22f);
        b.setBackground(bg);
        return b;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = 20;
        return lp;
    }

    private void setButtonsEnabled(boolean enabled) {
        btnFull.setEnabled(enabled);
        btnMirrorOnly.setEnabled(enabled);
        btnDisable.setEnabled(enabled);
        btnDiag.setEnabled(enabled);
        persistCheck.setEnabled(enabled);
        float alpha = enabled ? 1.0f : 0.55f;
        btnFull.setAlpha(alpha);
        btnMirrorOnly.setAlpha(alpha);
        btnDisable.setAlpha(alpha);
        btnDiag.setAlpha(alpha);
    }

    private File prepareBackendScript() throws IOException {
        File dst = new File(getFilesDir(), "backend.sh");
        try (InputStream src = getAssets().open("backend.sh");
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = src.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
        return dst;
    }

    /**
     * 探测可用的 su 二进制与参数：优先 su -mm，不支持 -mm 时自动回退普通 su（由 backend.sh 自动 nsenter 切入全局命名空间）。
     */
    private synchronized void ensureSuDetected() throws Exception {
        if (cachedSuBin != null) return;
        for (String bin : SU_CANDIDATES) {
            if (bin.startsWith("/") && !new File(bin).exists()) continue;
            if (probeSu(bin, true)) {
                cachedSuBin = bin;
                cachedSuUseMm = true;
                return;
            }
            if (probeSu(bin, false)) {
                cachedSuBin = bin;
                cachedSuUseMm = false;
                return;
            }
        }
        throw new IOException(
                "未获取到 Root 权限。\n\n"
                + "如你已升级 Magisk 31.1+ 或使用 SukiSU / KernelSU / APatch：\n"
                + "新版 Root 管理器已取消动态弹窗授权，请先打开对应管理器的「超级用户」页面，"
                + "手动为「哈基米镜头修复」打开授权开关，再回到本页操作。");
    }

    private boolean probeSu(String bin, boolean useMm) {
        try {
            List<String> args = new ArrayList<>();
            args.add(bin);
            if (useMm) args.add("-mm");
            args.add("-c");
            args.add("id -u");
            java.lang.Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            Future<String> f = drainAsync(p);
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                f.cancel(true);
                return false;
            }
            String out = f.get(3, TimeUnit.SECONDS).trim();
            return p.exitValue() == 0 && "0".equals(out);
        } catch (Exception ignored) {
            return false;
        }
    }

    private Future<String> drainAsync(java.lang.Process p) {
        return ioPool.submit(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                }
            }
            return out.toString("UTF-8").trim();
        });
    }

    private String runBackend(String argsLine) throws Exception {
        ensureSuDetected();
        File script = prepareBackendScript();
        String cmd = "sh '" + script.getAbsolutePath() + "' " + argsLine;
        List<String> argv = new ArrayList<>();
        argv.add(cachedSuBin);
        if (cachedSuUseMm) argv.add("-mm");
        argv.add("-c");
        argv.add(cmd);

        java.lang.Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
        Future<String> outFuture = drainAsync(p);
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            outFuture.cancel(true);
            throw new IOException("Root 操作超时，请检查 Root 管理器授权状态");
        }
        String result = outFuture.get(5, TimeUnit.SECONDS);
        if (p.exitValue() != 0) {
            // 若权限被撤回，清空缓存以便下次重新探测
            if (result.toLowerCase().contains("permission denied") || result.isEmpty()) {
                cachedSuBin = null;
            }
            throw new IOException(result.isEmpty()
                    ? "Root 操作失败，请确认已在 Magisk / SukiSU 超级用户页授予本应用权限"
                    : result);
        }
        return result;
    }

    private void refreshStatus() {
        if (busy) return;
        busy = true;
        setButtonsEnabled(false);
        work.execute(() -> {
            try {
                String res = runBackend("status");
                renderStatus(res, null);
            } catch (Exception e) {
                renderError(e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    private void runDynamicApply(boolean fullMode) {
        if (busy) return;
        busy = true;
        boolean persist = persistCheck.isChecked();
        setButtonsEnabled(false);
        statusTitle.setText(fullMode
                ? "正在动态分析当前固件并开启全软件 2× 适配…"
                : "正在动态分析当前固件并切换为仅修 2× 镜像…");
        statusTitle.setTextColor(0xfff0c674);
        statusDetail.setText("最长约 20 秒，请勿在切换过程中打开相机");

        work.execute(() -> {
            File stageOrig = new File(getFilesDir(), "stage_orig");
            File stagePatch = new File(getFilesDir(), "stage_patched");
            boolean wasMounted = false;
            try {
                deleteRecursive(stageOrig);
                deleteRecursive(stagePatch);

                // 先由 App 进程自身创建目录与 5 个占位文件，确保 inode 天然携带当前 App 完整 SELinux MCS 类别
                if (!stageOrig.mkdirs()) {
                    throw new IOException("无法创建暂存目录: " + stageOrig.getAbsolutePath());
                }
                for (String fname : new String[]{"sensor.bin", "swflip.so", "chi.so", "table.so", "overlap.json"}) {
                    if (!new File(stageOrig, fname).createNewFile()) {
                        throw new IOException("无法创建暂存文件: " + fname);
                    }
                }

                String uid = String.valueOf(Process.myUid());
                String stagedOut = runBackend("stage_orig '" + stageOrig.getAbsolutePath() + "' " + uid);
                String fp = parseValue(stagedOut, "FP=");
                wasMounted = "1".equals(parseValue(stagedOut, "WAS_MOUNTED="));

                DynamicPatcher.PatchBundle bundle = DynamicPatcher.buildAll(stageOrig, stagePatch, fp, fullMode);

                if (fullMode && !bundle.canFull()) {
                    // 安全拦截：绝不盲打不匹配的新固件二进制；若此前已解挂旧补丁，恢复相机服务干净态
                    if (wasMounted) {
                        try { runBackend("disable force"); } catch (Exception ignored) {}
                    }
                    StringBuilder warn = new StringBuilder();
                    warn.append("检测到当前系统固件结构与全量路由补丁不完全匹配，为防止相机崩溃已安全拦截：\n");
                    warn.append("• 2× 镜像传感器：").append(bundle.sensor.detail).append('\n');
                    warn.append("• 自带相机防翻转：").append(bundle.swflip.detail).append('\n');
                    warn.append("• 全局 2× 路由 (chi)：").append(bundle.chi.detail).append('\n');
                    warn.append("• 角色表 (table)：").append(bundle.table.detail).append('\n');
                    warn.append("• 扫码兼容 (overlap)：").append(bundle.overlap.detail).append('\n');
                    if (bundle.canMirrorOnly()) {
                        warn.append("\n建议：你现在可直接点击「仅修 2× 镜像」先恢复 2× 镜像与自带相机正常，同时点击「导出当前固件诊断文件」以便快速追加新系统路由支持。");
                    }
                    renderError(warn.toString());
                    return;
                }
                if (!fullMode && !bundle.canMirrorOnly()) {
                    if (wasMounted) {
                        try { runBackend("disable force"); } catch (Exception ignored) {}
                    }
                    String warn = "当前固件未能通过动态结构校验，已安全中止：\n"
                            + "• 2× 镜像传感器：" + bundle.sensor.detail + "\n"
                            + "• 自带相机防翻转：" + bundle.swflip.detail;
                    renderError(warn);
                    return;
                }

                String modeArg = fullMode ? "full" : "mirror_only";
                String res = runBackend("apply " + modeArg + " '" + stagePatch.getAbsolutePath() + "' " + (persist ? "1" : "0"));

                StringBuilder note = new StringBuilder();
                if (fullMode) {
                    note.append("切换成功！全软件默认后摄已切至背面 2× 并修复镜像与自带相机翻转。\n");
                    note.append("• 传感器：").append(bundle.sensor.detail).append('\n');
                    note.append("• 防翻转：").append(bundle.swflip.detail).append('\n');
                    note.append("• 路由库：").append(bundle.chi.detail).append('\n');
                    note.append("• 角色表：").append(bundle.table.detail).append('\n');
                    note.append("• 扫码项：").append(bundle.overlap.detail);
                } else {
                    note.append("切换成功！仅保留 2× 镜像与自带相机防翻转，第三方默认后摄已恢复 1×。\n");
                    note.append("• 传感器：").append(bundle.sensor.detail).append('\n');
                    note.append("• 防翻转：").append(bundle.swflip.detail);
                }
                renderStatus(res, note.toString());
            } catch (Exception e) {
                if (wasMounted) {
                    try { runBackend("disable force"); } catch (Exception ignored) {}
                }
                renderError(e.getMessage() != null ? e.getMessage() : e.toString());
            } finally {
                deleteRecursive(stageOrig);
                deleteRecursive(stagePatch);
            }
        });
    }

    private void runDisable() {
        if (busy) return;
        busy = true;
        setButtonsEnabled(false);
        statusTitle.setText("正在卸载补丁并恢复原厂配置…");
        statusTitle.setTextColor(0xfff0c674);
        statusDetail.setText("最长约 20 秒，请勿在切换过程中打开相机");

        work.execute(() -> {
            try {
                String res = runBackend("disable");
                renderStatus(res, "已彻底恢复原厂相机配置，且开机自启模块已移除。");
            } catch (Exception e) {
                renderError(e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    private void runExportDiag() {
        if (busy) return;
        busy = true;
        setButtonsEnabled(false);
        statusTitle.setText("正在导出当前固件诊断信息…");
        statusTitle.setTextColor(0xfff0c674);
        statusDetail.setText("仅导出系统版本与相机驱动文件至下载目录，不含任何个人隐私或照片");

        work.execute(() -> {
            try {
                String diagOut = runBackend("export_diag");
                String dir = parseValue(diagOut, "DIAG_DIR=");
                boolean copiedOrig = "1".equals(parseValue(diagOut, "COPIED_ORIG="));
                String statusOut = runBackend("status");
                String note = copiedOrig
                        ? "已导出原厂诊断文件至：" + dir
                        : "已导出系统摘要至：" + dir + "（当前补丁处于开启状态，如需导出原厂二进制，请先点「恢复原厂」再导出）";
                renderStatus(statusOut, note);
            } catch (Exception e) {
                renderError(e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    private void renderStatus(String output, String extraNote) {
        String mode = parseValue(output, "MODE=");
        String boot = parseValue(output, "BOOT=");
        String rootEnv = parseValue(output, "ROOT_ENV=");
        String rom = parseValue(output, "ROM=");
        String androidVer = parseValue(output, "ANDROID=");

        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            busy = false;
            setButtonsEnabled(true);
            String title;
            int color;
            if ("full".equals(mode)) {
                title = "已开启：全软件背面 2× + 镜像修复";
                color = 0xff6be6a4;
            } else if ("mirror_only".equals(mode)) {
                title = "已开启：仅 2× 镜像修复（默认 1×）";
                color = 0xff7fb6ff;
            } else if ("disabled".equals(mode)) {
                title = "未开启：当前为原厂配置";
                color = 0xffc3c7cf;
            } else if ("legacy".equals(mode)) {
                title = "检测到旧版挂载（v1.3.x）";
                color = 0xfff0c674;
            } else if ("ota_ready".equals(mode)) {
                title = "检测到系统已升级（已自动保护）";
                color = 0xfff0c674;
            } else {
                title = "状态异常：" + mode;
                color = 0xffff8a80;
            }

            String bootDesc;
            if ("full".equals(boot)) bootDesc = "开机自动生效：已开启（全软件 2× + 镜像修复）";
            else if ("mirror_only".equals(boot)) bootDesc = "开机自动生效：已开启（仅 2× 镜像修复）";
            else bootDesc = "开机自动生效：未开启";

            StringBuilder detail = new StringBuilder();
            detail.append("运行环境：").append(rootEnv)
                    .append(" · Android ").append(androidVer)
                    .append(" · ").append(rom).append('\n');
            detail.append(bootDesc);
            if ("legacy".equals(mode)) {
                detail.append("\n\n提示：请点击上方绿色按钮一键升级为 v1.4 动态适配与双阶段开机模块。");
            } else if ("ota_ready".equals(mode)) {
                detail.append("\n\n提示：开机模块已自动跳过旧补丁防止异常，点击上方按钮即可自动适配当前新系统。");
            }
            if (extraNote != null && !extraNote.isEmpty()) {
                detail.append("\n\n").append(extraNote);
            }

            statusTitle.setText(title);
            statusTitle.setTextColor(color);
            statusDetail.setText(detail.toString());
        });
    }

    private void renderError(String message) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            busy = false;
            setButtonsEnabled(true);
            statusTitle.setText("操作未完成");
            statusTitle.setTextColor(0xffff8a80);
            statusDetail.setText(message);
        });
    }

    private static String parseValue(String output, String prefix) {
        for (String line : output.split("\\r?\\n")) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return "unknown";
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
