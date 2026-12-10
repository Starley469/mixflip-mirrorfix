package com.hmx.mirrorfix;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 哈基米镜头修复控制面板（纯 HAL/MIVI 系统级适配，无需 LSPosed）。
 */
public class ControlActivity extends Activity {
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();
    private TextView statusTitle;
    private TextView statusDetail;
    private CheckBox persistCheck;
    private Button btnFull;
    private Button btnMirrorOnly;
    private Button btnDisable;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(16, 18, 22));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(44, 72, 44, 56);
        scroll.addView(root);

        TextView title = makeText("哈基米镜头修复", 28, Color.WHITE);
        root.addView(title);
        root.addView(makeText("MIX Flip · 全软件系统级适配 v1.3.1", 14, 0xff9aa3b2));

        // 状态卡片
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(36, 32, 36, 32);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.rgb(26, 30, 38));
        cardBg.setCornerRadius(28f);
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = 32;
        cardLp.bottomMargin = 28;
        root.addView(card, cardLp);

        statusTitle = makeText("正在检测系统状态…", 21, 0xff7ee0a8);
        card.addView(statusTitle);
        statusDetail = makeText("正在核验当前 ROM 指纹与驱动挂载状态", 14, 0xffc6ccd6);
        card.addView(statusDetail);

        // 开机持久化选项（默认勾选）
        persistCheck = new CheckBox(this);
        persistCheck.setText("开机自动生效（推荐，重启后无需重新开启）");
        persistCheck.setTextColor(0xffe1e5ec);
        persistCheck.setTextSize(15);
        persistCheck.setChecked(true);
        LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(-1, -2);
        chkLp.bottomMargin = 28;
        root.addView(persistCheck, chkLp);

        btnFull = makeButton("开启全软件背面 2× + 镜像修复（推荐）", 0xff1f8f5f, Color.WHITE);
        btnFull.setOnClickListener(v -> runAction("enable_full"));
        root.addView(btnFull, buttonParams());

        btnMirrorOnly = makeButton("仅修 2× 镜像（恢复默认 1× 后摄）", 0xff2b579a, Color.WHITE);
        btnMirrorOnly.setOnClickListener(v -> runAction("enable_mirror"));
        root.addView(btnMirrorOnly, buttonParams());

        btnDisable = makeButton("完全恢复原厂配置（并停用开机生效）", 0xff3b414d, 0xffe6e9ef);
        btnDisable.setOnClickListener(v -> runAction("disable"));
        root.addView(btnDisable, buttonParams());

        TextView help = makeText(
                "功能说明：\n"
                + "• 「全软件背面 2× + 镜像修复」会在系统底层将默认后摄切至背面 2× 镜头，同时修复预览与成片的左右镜像与偏色。\n"
                + "• 小米自带相机依然完整保留 1× 与 2× 切换，且已修复自带相机合盖 1×/2× 拍照成片出现镜像翻转的问题。\n\n"
                + "权限说明：\n"
                + "• 本软件无网络权限、不收集也不上传任何个人数据；仅调用本地 Root 权限（su）用于只读挂载相机配置补丁、重启相机服务及写入 Magisk 开机自启模块。\n\n"
                + "注意事项：\n"
                + "• 仅适配 Xiaomi MIX Flip（OS3.0.306.0.WNICNXM），每次运行均严格校验系统指纹与文件 SHA-256；未来系统 OTA 升级后开机模块会自动跳过保护，避免系统异常。\n"
                + "• 切换模式前请先退出所有正在使用相机的页面，切换过程最长约 20 秒。\n\n"
                + "免责声明：\n"
                + "• 本工具仅面向个人硬件改装后的自用学习与研究，不修改只读系统分区，随时可一键恢复原厂；使用本工具产生的一切风险由使用者自行承担。\n\n"
                + "作者：哈基米汉堡",
                13, 0xff8e96a4);
        LinearLayout.LayoutParams helpLp = new LinearLayout.LayoutParams(-1, -2);
        helpLp.topMargin = 28;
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
        b.setPadding(24, 30, 24, 30);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(22f);
        b.setBackground(bg);
        return b;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = 22;
        return lp;
    }

    private void setButtonsEnabled(boolean enabled) {
        btnFull.setEnabled(enabled);
        btnMirrorOnly.setEnabled(enabled);
        btnDisable.setEnabled(enabled);
        persistCheck.setEnabled(enabled);
        float alpha = enabled ? 1.0f : 0.55f;
        btnFull.setAlpha(alpha);
        btnMirrorOnly.setAlpha(alpha);
        btnDisable.setAlpha(alpha);
    }

    private void prepareAssets() throws IOException {
        for (String name : new String[]{"backend.sh", "sensor-fixed.bin", "proj_overlap_config.json"}) {
            try (InputStream src = getAssets().open(name);
                 OutputStream dst = new FileOutputStream(new File(getFilesDir(), name))) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = src.read(buf)) >= 0) {
                    dst.write(buf, 0, n);
                }
            }
        }
    }

    private String runRoot(String action, boolean persist) throws Exception {
        String base = getFilesDir().getAbsolutePath();
        String cmd = "sh '" + base + "/backend.sh' " + action + " '" + base + "/sensor-fixed.bin' " + (persist ? "1" : "0") + " '" + base + "/proj_overlap_config.json'";
        Process p = new ProcessBuilder("su", "-mm", "-c", cmd).redirectErrorStream(true).start();
        // 先并发异步排空输出流，防止管道缓冲区满导致 waitFor 死锁
        Future<String> outFuture = ioPool.submit(() -> {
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
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            outFuture.cancel(true);
            throw new IOException("Root 操作超时，请检查 Magisk 授权");
        }
        String result = outFuture.get(5, TimeUnit.SECONDS);
        if (p.exitValue() != 0) {
            throw new IOException(result.isEmpty() ? "Root 操作失败，请检查 Root 授权" : result);
        }
        return result;
    }

    private void refreshStatus() {
        if (busy) return;
        busy = true;
        setButtonsEnabled(false);
        work.execute(() -> {
            try {
                prepareAssets();
                String res = runRoot("status", persistCheck.isChecked());
                renderStatus(res, null);
            } catch (Exception e) {
                renderError(e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    private void runAction(String action) {
        if (busy) return;
        busy = true;
        boolean persist = persistCheck.isChecked();
        setButtonsEnabled(false);
        String msg;
        if ("enable_full".equals(action)) msg = "正在开启全软件 2× 适配并重启相机服务…";
        else if ("enable_mirror".equals(action)) msg = "正在切换为仅修 2× 镜像模式…";
        else msg = "正在卸载补丁并恢复原厂配置…";
        statusTitle.setText(msg);
        statusTitle.setTextColor(0xfff0c674);
        statusDetail.setText("最长约 20 秒，请勿在切换过程中打开相机");

        work.execute(() -> {
            try {
                prepareAssets();
                String res = runRoot(action, persist);
                String note;
                if ("enable_full".equals(action)) {
                    note = "切换成功！当前所有软件打开后置摄像头都将直接使用已修复镜像的背面 2× 镜头。";
                } else if ("enable_mirror".equals(action)) {
                    note = "切换成功！当前仅保留 2× 镜像修复，第三方软件默认后摄已恢复为原厂 1×。";
                } else {
                    note = "已彻底恢复原厂相机配置，且开机自启模块已移除。";
                }
                renderStatus(res, note);
            } catch (Exception e) {
                renderError(e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    private void renderStatus(String output, String extraNote) {
        String mode = parseValue(output, "MODE=");
        String boot = parseValue(output, "BOOT=");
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
            } else {
                title = "状态异常：" + mode;
                color = 0xffff8a80;
            }
            String bootDesc;
            if ("full".equals(boot)) bootDesc = "开机自动生效：已开启（全软件 2× + 镜像修复）";
            else if ("mirror_only".equals(boot)) bootDesc = "开机自动生效：已开启（仅 2× 镜像修复）";
            else bootDesc = "开机自动生效：未开启";

            statusTitle.setText(title);
            statusTitle.setTextColor(color);
            statusDetail.setText(extraNote == null ? bootDesc : (bootDesc + "\n\n" + extraNote));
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
}
