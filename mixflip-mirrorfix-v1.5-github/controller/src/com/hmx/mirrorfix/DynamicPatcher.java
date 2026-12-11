package com.hmx.mirrorfix;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * 跨系统版本动态补丁生成器（v1.4）。
 * 直接读取当前设备 /odm 下的原厂文件，通过结构/ELF64/特征码/JSON 增量解析生成补丁，
 * 避免硬编码单一 ROM 指纹与固定偏移；任意一项未通过唯一性校验时严禁盲改。
 */
public final class DynamicPatcher {

    public static final String CHI_KNOWN_ORIG_SHA =
            "b5016110a27ef8a92116f4c22ee8fb2d41a255f6460ebef42d0deffba831b887";

    public static final class PatchItem {
        public final String key;
        public final boolean ok;
        public final boolean exactKnown;
        public final String origSha;
        public final String fixSha;
        public final String detail;
        public final byte[] patchedBytes;

        private PatchItem(String key, boolean ok, boolean exactKnown,
                          String origSha, String fixSha, String detail, byte[] patchedBytes) {
            this.key = key;
            this.ok = ok;
            this.exactKnown = exactKnown;
            this.origSha = origSha;
            this.fixSha = fixSha;
            this.detail = detail;
            this.patchedBytes = patchedBytes;
        }

        public static PatchItem success(String key, boolean exactKnown, String origSha,
                                        byte[] patched, String detail) {
            return new PatchItem(key, true, exactKnown, origSha, sha256Hex(patched), detail, patched);
        }

        public static PatchItem fail(String key, String origSha, String reason) {
            return new PatchItem(key, false, false, origSha, "", reason, null);
        }
    }

    public static final class PatchBundle {
        public final PatchItem sensor;
        public final PatchItem swflip;
        public final PatchItem chi;
        public final PatchItem table;
        public final PatchItem overlap;

        public PatchBundle(PatchItem sensor, PatchItem swflip, PatchItem chi,
                           PatchItem table, PatchItem overlap) {
            this.sensor = sensor;
            this.swflip = swflip;
            this.chi = chi;
            this.table = table;
            this.overlap = overlap;
        }

        public boolean canMirrorOnly() {
            return sensor.ok && swflip.ok;
        }

        public boolean canFull() {
            return sensor.ok && swflip.ok && chi.ok && table.ok && overlap.ok;
        }
    }

    private DynamicPatcher() {}

    /**
     * 基于暂存的原厂文件目录生成全部动态补丁，并写入输出目录与 manifest.env。
     */
    public static PatchBundle buildAll(File origDir, File outDir, String fingerprint, boolean needRoute) throws IOException {
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IOException("无法创建输出目录: " + outDir.getAbsolutePath());
        }

        PatchItem sensor = patchSensorBin(readAllBytes(new File(origDir, "sensor.bin")));
        PatchItem swflip = patchSwflipSo(readAllBytes(new File(origDir, "swflip.so")));

        PatchItem chi;
        PatchItem table;
        PatchItem overlap;
        if (needRoute) {
            chi = patchChiSo(readAllBytes(new File(origDir, "chi.so")));
            table = patchTableSo(readAllBytes(new File(origDir, "table.so")));
            overlap = patchOverlapJson(readAllBytes(new File(origDir, "overlap.json")));
        } else {
            chi = inspectOnly("chi", new File(origDir, "chi.so"));
            table = inspectOnly("table", new File(origDir, "table.so"));
            overlap = inspectOnly("overlap", new File(origDir, "overlap.json"));
        }

        if (sensor.ok) writeAllBytes(new File(outDir, "sensor-fixed.bin"), sensor.patchedBytes);
        if (swflip.ok) writeAllBytes(new File(outDir, "swflip-fixed.so"), swflip.patchedBytes);
        if (needRoute && chi.ok && table.ok && overlap.ok) {
            writeAllBytes(new File(outDir, "chi-fixed.so"), chi.patchedBytes);
            writeAllBytes(new File(outDir, "table-fixed.so"), table.patchedBytes);
            writeAllBytes(new File(outDir, "proj_overlap_config.json"), overlap.patchedBytes);
        }

        // 生成供 backend.sh 与开机双阶段模块校验的 manifest.env（单引号安全封装）
        StringBuilder env = new StringBuilder();
        env.append("FP_EXPECTED=").append(shellQuote(fingerprint)).append('\n');
        env.append("SENSOR_ORIG=").append(sensor.origSha).append('\n');
        env.append("SENSOR_FIXED=").append(sensor.ok ? sensor.fixSha : "").append('\n');
        env.append("SWF_ORIG=").append(swflip.origSha).append('\n');
        env.append("SWF_FIXED=").append(swflip.ok ? swflip.fixSha : "").append('\n');
        env.append("CHI_ORIG=").append(chi.origSha).append('\n');
        env.append("CHI_FIXED=").append(chi.ok ? chi.fixSha : "").append('\n');
        env.append("TBL_ORIG=").append(table.origSha).append('\n');
        env.append("TBL_FIXED=").append(table.ok ? table.fixSha : "").append('\n');
        env.append("OVL_ORIG=").append(overlap.origSha).append('\n');
        env.append("OVL_FIXED=").append(overlap.ok ? overlap.fixSha : "").append('\n');
        writeAllBytes(new File(outDir, "manifest.env"), env.toString().getBytes(StandardCharsets.UTF_8));

        return new PatchBundle(sensor, swflip, chi, table, overlap);
    }

    private static PatchItem inspectOnly(String key, File file) throws IOException {
        byte[] raw = readAllBytes(file);
        String sha = sha256Hex(raw);
        return new PatchItem(key, false, false, sha, "", "仅镜像模式跳过路由修补", null);
    }

    /**
     * 1. 动态解析高通 OV60A40 CamX 传感器二进制：
     *    自动读取头表 -> 翻转全部 0x3820 bit2 -> 动态定位 CFA 模式数组翻转 ^2 -> 重算末尾 CRC32。
     */
    public static PatchItem patchSensorBin(byte[] orig) {
        String origSha = sha256Hex(orig);
        try {
            byte[] magic = "QTI Chromatix Header".getBytes(StandardCharsets.US_ASCII);
            if (orig.length < 0x100 || !startsWith(orig, magic)) {
                return PatchItem.fail("sensor", origSha, "非 QTI Chromatix 传感器格式");
            }
            int tableOff = u32le(orig, 0x0b8);
            int tableSize = u32le(orig, 0x0bc);
            int dataOff = u32le(orig, 0x0d0);
            int dataSize = u32le(orig, 0x0d4);
            if (tableOff <= 0 || tableSize <= 0 || (tableSize & 15) != 0
                    || tableOff + tableSize > orig.length
                    || dataOff <= 0 || dataSize <= 0
                    || dataOff + dataSize != orig.length - 4) {
                return PatchItem.fail("sensor", origSha, "传感器段表边界校验失败");
            }

            // 解析引用表并建立 value(0..255) -> 首个 canonical refId 映射
            Map<Integer, int[]> entries = new HashMap<>(tableSize / 16);
            Map<Integer, Integer> valToRef = new HashMap<>();
            for (int off = tableOff; off < tableOff + tableSize; off += 16) {
                int ident = u32le(orig, off);
                int rel = u32le(orig, off + 4);
                int sz = u32le(orig, off + 8);
                int canon = u32le(orig, off + 12);
                if (rel < 0 || sz < 0 || rel + sz > dataSize || entries.containsKey(ident)) {
                    return PatchItem.fail("sensor", origSha, "传感器引用表损坏");
                }
                entries.put(ident, new int[]{rel, sz, canon});
                if (sz == 4 && ident == canon) {
                    int val = u32le(orig, dataOff + rel);
                    if (val >= 0 && val <= 255 && !valToRef.containsKey(val)) {
                        valToRef.put(val, ident);
                    }
                }
            }

            byte[] out = Arrays.copyOf(orig, orig.length);

            // 扫描数据区所有 0x3820 寄存器写入记录
            int regCount = 0;
            int limit = dataOff + dataSize - 36;
            for (int pos = dataOff; pos <= limit; pos++) {
                if (orig[pos] != 0x20 || orig[pos + 1] != 0x38 || orig[pos + 2] != 0 || orig[pos + 3] != 0) {
                    continue;
                }
                if (u32le(orig, pos + 4) != 1
                        || u32le(orig, pos + 12) != 2
                        || u32le(orig, pos + 16) != 1
                        || u32le(orig, pos + 20) != 0
                        || u32le(orig, pos + 24) != 1) {
                    continue;
                }
                int refId = u32le(orig, pos + 8);
                int[] ent = entries.get(refId);
                if (ent == null || ent[1] != 4) continue;
                int oldVal = u32le(orig, dataOff + ent[0]);
                if (oldVal < 0 || oldVal > 255) continue;
                int newVal = oldVal ^ 4;
                Integer newRef = valToRef.get(newVal);
                if (newRef == null) {
                    return PatchItem.fail("sensor", origSha, "缺少 0x3820 目标值常量引用: " + newVal);
                }
                putU32le(out, pos + 8, newRef);
                regCount++;
            }
            if (regCount < 1) {
                return PatchItem.fail("sensor", origSha, "未找到 0x3820 镜像寄存器记录");
            }

            // 动态查找唯一 CFA 模式数组（每模式 364 字节）
            List<int[]> cfaMatches = new ArrayList<>();
            for (Map.Entry<Integer, int[]> e : entries.entrySet()) {
                int rel = e.getValue()[0];
                int sz = e.getValue()[1];
                if (sz < 364 || (sz % 364) != 0) continue;
                int modes = sz / 364;
                boolean ok = true;
                for (int i = 0; i < modes; i++) {
                    int base = dataOff + rel + i * 364;
                    int i0 = u32le(orig, base);
                    int i1 = u32le(orig, base + 4);
                    int i2 = u32le(orig, base + 8);
                    int i3 = u32le(orig, base + 12);
                    int i4 = u32le(orig, base + 16);
                    int i5 = u32le(orig, base + 20);
                    int i6 = u32le(orig, base + 24);
                    int i7 = u32le(orig, base + 28);
                    if (!(i0 == 0 && i2 == 0 && i4 == 0
                            && i3 == i1 + 1 && i5 == i3 + 1
                            && i6 >= 0 && i6 <= 3
                            && i7 >= 1 && i7 <= 4)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    cfaMatches.add(new int[]{rel, modes});
                }
            }
            if (cfaMatches.size() != 1) {
                return PatchItem.fail("sensor", origSha, "CFA 模式数组匹配不唯一: " + cfaMatches.size());
            }
            int cfaRel = cfaMatches.get(0)[0];
            int cfaModes = cfaMatches.get(0)[1];
            for (int i = 0; i < cfaModes; i++) {
                int off = dataOff + cfaRel + i * 364 + 24;
                int oldCfa = u32le(out, off);
                putU32le(out, off, oldCfa ^ 2);
            }

            // 重算末尾 CRC32
            CRC32 crc = new CRC32();
            crc.update(out, 0, out.length - 4);
            putU32le(out, out.length - 4, (int) crc.getValue());

            return PatchItem.success("sensor", false, origSha, out,
                    "动态适配成功（" + regCount + " 条 0x3820 + " + cfaModes + " 模式 CFA）");
        } catch (Exception e) {
            return PatchItem.fail("sensor", origSha, "解析异常: " + e.getMessage());
        }
    }

    /**
     * 2. 动态解析 ELF64 com.xiaomi.plugin.swflip.so：
     *    定位导出函数 MiSwFlipPlugin::isEnabled -> 查找 "xiaomi.flip.enabled" 引用后的唯一 cset wN, ne -> 改为 mov wN, wzr。
     */
    public static PatchItem patchSwflipSo(byte[] orig) {
        String origSha = sha256Hex(orig);
        try {
            if (!isElf64Aarch64(orig)) {
                return PatchItem.fail("swflip", origSha, "非 ELF64 AArch64 文件");
            }
            long eShoff = u64le(orig, 0x28);
            int eShentsize = u16le(orig, 0x3a);
            int eShnum = u16le(orig, 0x3c);
            if (eShoff <= 0 || eShentsize < 64 || eShnum <= 0 || eShoff + (long) eShentsize * eShnum > orig.length) {
                return PatchItem.fail("swflip", origSha, "ELF 节头表越界");
            }

            long[] shType = new long[eShnum];
            long[] shAddr = new long[eShnum];
            long[] shOff = new long[eShnum];
            long[] shSize = new long[eShnum];
            int[] shLink = new int[eShnum];
            long[] shEntsize = new long[eShnum];
            for (int i = 0; i < eShnum; i++) {
                int p = (int) (eShoff + (long) i * eShentsize);
                shType[i] = u32leUnsigned(orig, p + 4);
                shAddr[i] = u64le(orig, p + 16);
                shOff[i] = u64le(orig, p + 24);
                shSize[i] = u64le(orig, p + 32);
                shLink[i] = u32le(orig, p + 40);
                shEntsize[i] = u64le(orig, p + 56);
            }

            long funcVa = -1, funcSize = -1;
            int funcFoff = -1;
            int fuzzyCount = 0;
            long fuzzyVa = -1, fuzzySize = -1;
            int fuzzyFoff = -1;

            for (int i = 0; i < eShnum; i++) {
                if (shType[i] != 11L || shEntsize[i] < 24) continue; // SHT_DYNSYM
                int strIdx = shLink[i];
                if (strIdx < 0 || strIdx >= eShnum) continue;
                int strTabOff = (int) shOff[strIdx];
                for (long p = shOff[i]; p + 24 <= shOff[i] + shSize[i]; p += shEntsize[i]) {
                    int stName = u32le(orig, (int) p);
                    int stShndx = u16le(orig, (int) p + 6);
                    long stVal = u64le(orig, (int) p + 8);
                    long stSz = u64le(orig, (int) p + 16);
                    if (stShndx <= 0 || stShndx >= eShnum || stSz <= 0) continue;
                    String sym = readCString(orig, strTabOff + stName);
                    if ("_ZN14MiSwFlipPlugin9isEnabledE9MiaParams".equals(sym)) {
                        funcVa = stVal;
                        funcSize = stSz;
                        funcFoff = (int) (shOff[stShndx] + (stVal - shAddr[stShndx]));
                        break;
                    } else if (sym.contains("MiSwFlipPlugin") && sym.contains("isEnabled")) {
                        fuzzyCount++;
                        fuzzyVa = stVal;
                        fuzzySize = stSz;
                        fuzzyFoff = (int) (shOff[stShndx] + (stVal - shAddr[stShndx]));
                    }
                }
            }
            if (funcFoff < 0 && fuzzyCount == 1) {
                funcVa = fuzzyVa;
                funcSize = fuzzySize;
                funcFoff = fuzzyFoff;
            }
            if (funcFoff < 0 || funcFoff + funcSize > orig.length) {
                return PatchItem.fail("swflip", origSha, "未找到 MiSwFlipPlugin::isEnabled 符号");
            }

            byte[] tag = "xiaomi.flip.enabled\0".getBytes(StandardCharsets.US_ASCII);
            int strFoff = indexOf(orig, tag, 0);
            if (strFoff < 0) {
                return PatchItem.fail("swflip", origSha, "未找到 xiaomi.flip.enabled 字符串");
            }
            long strVa = -1;
            for (int i = 0; i < eShnum; i++) {
                if (shAddr[i] != 0 && strFoff >= shOff[i] && strFoff < shOff[i] + shSize[i]) {
                    strVa = shAddr[i] + (strFoff - shOff[i]);
                    break;
                }
            }
            if (strVa < 0) {
                return PatchItem.fail("swflip", origSha, "无法映射字符串虚拟地址");
            }

            long[] adrpPage = new long[32];
            boolean[] adrpValid = new boolean[32];
            int refOff = -1;
            List<int[]> csetHits = new ArrayList<>();

            int endFoff = (int) (funcFoff + funcSize);
            for (int off = funcFoff; off + 4 <= endFoff; off += 4) {
                long va = funcVa + (off - funcFoff);
                int insn = u32le(orig, off);
                if ((insn & 0x9F000000) == 0x90000000) { // ADRP
                    int rd = insn & 0x1F;
                    long immlo = (insn >>> 29) & 3L;
                    long immhi = (insn >>> 5) & 0x7FFFFL;
                    long imm = (immhi << 2) | immlo;
                    if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
                    adrpPage[rd] = (va & ~0xFFFL) + (imm << 12);
                    adrpValid[rd] = true;
                } else if ((insn & 0xFF800000) == 0x91000000) { // ADD Xd, Xn, #imm12
                    int rn = (insn >>> 5) & 0x1F;
                    long imm12 = (insn >>> 10) & 0xFFFL;
                    if (((insn >>> 22) & 1) != 0) imm12 <<= 12;
                    if (adrpValid[rn] && adrpPage[rn] + imm12 == strVa) {
                        refOff = off;
                    }
                }
                if (refOff >= 0 && off > refOff && off - refOff <= 64) {
                    if ((insn & 0xFFFFFFE0) == 0x1A9F07E0) { // cset wN, ne
                        csetHits.add(new int[]{off, insn & 0x1F});
                    }
                }
            }
            if (csetHits.size() != 1) {
                return PatchItem.fail("swflip", origSha, "isEnabled 内 cset 定位不唯一: " + csetHits.size());
            }
            int patchOff = csetHits.get(0)[0];
            int reg = csetHits.get(0)[1];
            byte[] out = Arrays.copyOf(orig, orig.length);
            putU32le(out, patchOff, 0x2A1F03E0 | reg); // mov wN, wzr
            return PatchItem.success("swflip", false, origSha, out,
                    String.format("ELF64 动态定位成功（0x%x: w%d 清零）", patchOff, reg));
        } catch (Exception e) {
            return PatchItem.fail("swflip", origSha, "ELF 解析异常: " + e.getMessage());
        }
    }

    /**
     * 3. 动态定位 libchxlogicalcameratable.so 中 (0, 64) -> (0, 20)。
     */
    public static PatchItem patchTableSo(byte[] orig) {
        String origSha = sha256Hex(orig);
        try {
            if (!isElf64Aarch64(orig)) {
                return PatchItem.fail("table", origSha, "非 ELF64 AArch64 文件");
            }
            // 锚点序列：(2,0), (1,1), (3,20), (4,60)
            byte[] anchor = packU32s(2, 0, 1, 1, 3, 20, 4, 60);
            List<Integer> anchorHits = new ArrayList<>();
            int pos = indexOf(orig, anchor, 0);
            while (pos >= 0) {
                anchorHits.add(pos);
                pos = indexOf(orig, anchor, pos + 4);
            }
            if (anchorHits.size() != 1) {
                return PatchItem.fail("table", origSha, "角色表锚点匹配不唯一: " + anchorHits.size());
            }
            int base = anchorHits.get(0);
            int winStart = Math.max(0, base - 32);
            int winEnd = Math.min(orig.length - 8, base + 128);
            List<Integer> pairHits = new ArrayList<>();
            for (int off = winStart; off <= winEnd; off += 8) {
                if (u32le(orig, off) == 0 && u32le(orig, off + 4) == 64) {
                    pairHits.add(off);
                }
            }
            if (pairHits.size() != 1) {
                return PatchItem.fail("table", origSha, "未唯一命中 (0, 64) 条目: " + pairHits.size());
            }
            int targetOff = pairHits.get(0);
            byte[] out = Arrays.copyOf(orig, orig.length);
            putU32le(out, targetOff + 4, 20);
            return PatchItem.success("table", false, origSha, out,
                    String.format("特征序列动态定位成功（0x%x: 64 -> 20）", targetOff + 4));
        } catch (Exception e) {
            return PatchItem.fail("table", origSha, "解析异常: " + e.getMessage());
        }
    }

    /**
     * 4. com.qti.chi.override.so 跨版本语义动态解析器（同时兼容 HyperOS 3 / HyperOS 4 及后续小版本）：
     *    - 通过 ELF64 .text 扫描定位同时包含 "MultiCamera3Part" 与 "MultiCameraFoldSwitch" 的 ruyi 专属块；
     *    - 实证物理相机表 elem[0]=="WidePhysicalCam" 且 elem[1]=="TelePhysicalCam"；
     *    - 按指令语义（完全不依赖寄存器号或固定偏移）唯一匹配 6 个补丁位点，任一校验失败则安全拦截绝不盲打。
     */
    public static PatchItem patchChiSo(byte[] orig) {
        String origSha = sha256Hex(orig);
        try {
            if (!isElf64Aarch64(orig)) {
                return PatchItem.fail("chi", origSha, "非 ELF64 AArch64 文件");
            }
            long eShoff = u64le(orig, 0x28);
            int eShentsize = u16le(orig, 0x3a);
            int eShnum = u16le(orig, 0x3c);
            int eShstrndx = u16le(orig, 0x3e);
            if (eShoff <= 0 || eShentsize < 64 || eShnum <= 0 || eShstrndx >= eShnum
                    || eShoff + (long) eShentsize * eShnum > orig.length) {
                return PatchItem.fail("chi", origSha, "ELF 节头表越界");
            }

            long[] shName = new long[eShnum];
            long[] shAddr = new long[eShnum];
            long[] shOff = new long[eShnum];
            long[] shSize = new long[eShnum];
            for (int i = 0; i < eShnum; i++) {
                int p = (int) (eShoff + (long) i * eShentsize);
                shName[i] = u32leUnsigned(orig, p);
                shAddr[i] = u64le(orig, p + 16);
                shOff[i] = u64le(orig, p + 24);
                shSize[i] = u64le(orig, p + 32);
            }
            int shstrOff = (int) shOff[eShstrndx];
            int textIdx = -1;
            for (int i = 0; i < eShnum; i++) {
                if (".text".equals(readCString(orig, shstrOff + (int) shName[i]))) {
                    textIdx = i;
                    break;
                }
            }
            if (textIdx < 0) {
                return PatchItem.fail("chi", origSha, "未找到 .text 代码段");
            }

            long m3pVa = findStringVa(orig, "MultiCamera3Part", shAddr, shOff, shSize);
            long foldVa = findStringVa(orig, "MultiCameraFoldSwitch", shAddr, shOff, shSize);
            long wideVa = findStringVa(orig, "WidePhysicalCam", shAddr, shOff, shSize);
            long teleVa = findStringVa(orig, "TelePhysicalCam", shAddr, shOff, shSize);
            if (m3pVa < 0 || foldVa < 0 || wideVa < 0 || teleVa < 0) {
                return PatchItem.fail("chi", origSha, "缺少关键相机拓扑字符串");
            }

            long textVa = shAddr[textIdx];
            int textOff = (int) shOff[textIdx];
            int textEnd = textOff + (int) shSize[textIdx];

            // 找到所有 MultiCamera3Part 的引用点，并筛选其后 0x200 字节内含 MultiCameraFoldSwitch 引用的 ruyi 唯一块
            List<Integer> m3pRefs = findAdrpAddXrefs(orig, textOff, textEnd, textVa, m3pVa);
            List<Integer> ruyiBlocks = new ArrayList<>();
            for (int refOff : m3pRefs) {
                int winEnd = Math.min(textEnd, refOff + 0x240);
                List<Integer> foldRefs = findAdrpAddXrefs(orig, refOff, winEnd, textVa + (refOff - textOff), foldVa);
                if (!foldRefs.isEmpty()) {
                    ruyiBlocks.add(refOff);
                }
            }
            if (ruyiBlocks.size() != 1) {
                return PatchItem.fail("chi", origSha,
                        "未唯一命中 ruyi MultiCamera3Part 折叠块（命中 " + ruyiBlocks.size() + " 处），已安全拦截");
            }

            int blockOff = ruyiBlocks.get(0);
            int scanEnd = Math.min(textEnd, blockOff + 0x100);

            // 1. 识别结构体基址寄存器 baseReg（mov xBase, x0）
            int baseReg = -1;
            for (int off = blockOff + 4; off < Math.min(scanEnd, blockOff + 0x20); off += 4) {
                int ins = u32le(orig, off);
                if ((ins & 0xFFE0FFE0) == 0xAA0003E0 && ((ins >>> 16) & 31) == 0) {
                    baseReg = ins & 31;
                    break;
                }
            }
            if (baseReg < 0) {
                return PatchItem.fail("chi", origSha, "无法识别 MultiCamera3Part 结构体基址寄存器");
            }

            // 2. 扫描块内前两次 BL（均为 alloc），并解析第一次 BL 后加载物理相机表的指针寄存器
            int bl1Off = -1, bl2Off = -1;
            long bl1Target = -1;
            for (int off = blockOff; off < scanEnd; off += 4) {
                int ins = u32le(orig, off);
                if ((ins & 0xFC000000) == 0x94000000) {
                    long target = decodeBlTarget(textVa + (off - textOff), ins);
                    if (bl1Off < 0) {
                        bl1Off = off;
                        bl1Target = target;
                    } else if (target == bl1Target) {
                        bl2Off = off;
                        break;
                    }
                }
            }
            if (bl1Off < 0 || bl2Off < 0) {
                return PatchItem.fail("chi", origSha, "未匹配到物理相机与切换列表的连续分配调用");
            }

            // 3. 在 [bl1Off, bl2Off) 内定位常量表地址（验证 elem[0]==WidePhysicalCam, elem[1]==TelePhysicalCam）
            long[] adrpPage = new long[32];
            boolean[] adrpValid = new boolean[32];
            int arrReg = -1;
            for (int off = bl1Off + 4; off < bl2Off; off += 4) {
                int ins = u32le(orig, off);
                long va = textVa + (off - textOff);
                if ((ins & 0x9F000000) == 0x90000000) {
                    int rd = ins & 31;
                    adrpPage[rd] = decodeAdrpPage(va, ins);
                    adrpValid[rd] = true;
                } else if ((ins & 0xFFC00000) == 0x91000000) {
                    int rd = ins & 31;
                    int rn = (ins >>> 5) & 31;
                    long imm12 = (ins >>> 10) & 0xFFFL;
                    if (adrpValid[rn]) {
                        long candVa = adrpPage[rn] + imm12;
                        int candFoff = vaToFileOffset(candVa, shAddr, shOff, shSize);
                        if (candFoff >= 0 && candFoff + 64 <= orig.length) {
                            if (u64le(orig, candFoff) == wideVa && u64le(orig, candFoff + 32) == teleVa) {
                                arrReg = rd;
                                break;
                            }
                        }
                    }
                }
            }
            if (arrReg < 0) {
                return PatchItem.fail("chi", origSha, "未实证命中 WidePhysicalCam+TelePhysicalCam 静态数组");
            }

            // 4. 在 [bl1Off, bl2Off) 内定位：
            //    - 位点1: add xEnd, x0, #0x40
            //    - 从 [xArr, #0] 加载 (qW1, qW2) 与 [xArr, #0x20] 加载 (qT1, qT2)
            //    - 位点2: stp qW1, qW2, [x0, #0]
            //    - 确认存在清零 transition vector 的 stp xzr, xzr, [xBase, #0x38] 与 stp xEnd, xzr, [xBase, #0x28]
            int add40Off = -1, endReg = -1;
            int qW1 = -1, qW2 = -1, qT1 = -1, qT2 = -1;
            int stpElem0Off = -1;
            boolean hasZero38 = false, hasZero30 = false;
            int expectZero38 = 0xA9038000 | (31 << 10) | (baseReg << 5) | 31; // stp xzr, xzr, [xBase, #0x38]

            for (int off = bl1Off + 4; off < bl2Off; off += 4) {
                int ins = u32le(orig, off);
                if ((ins & 0xFFFFFFE0) == 0x91010000) { // add xEnd, x0, #0x40
                    if (add40Off >= 0) {
                        return PatchItem.fail("chi", origSha, "块内存在多个 add x?, x0, #0x40，已安全拦截");
                    }
                    add40Off = off;
                    endReg = ins & 31;
                } else if ((ins & 0xFFFF83E0) == (0xAD400000 | (arrReg << 5))) { // ldp qA, qB, [xArr, #0]
                    qW1 = ins & 31;
                    qW2 = (ins >>> 10) & 31;
                } else if ((ins & 0xFFFF83E0) == (0xAD410000 | (arrReg << 5))) { // ldp qA, qB, [xArr, #0x20]
                    qT1 = ins & 31;
                    qT2 = (ins >>> 10) & 31;
                } else if (ins == expectZero38) {
                    hasZero38 = true;
                }
            }
            if (add40Off < 0 || qW1 < 0 || qT1 < 0 || !hasZero38) {
                return PatchItem.fail("chi", origSha, "物理相机向量初始化指令校验不完整，已安全拦截");
            }

            int expectStpWide = 0xAD000000 | (qW2 << 10) | qW1; // stp qW1, qW2, [x0, #0]
            int expectZero30 = 0xA9028000 | (31 << 10) | (baseReg << 5) | endReg; // stp xEnd, xzr, [xBase, #0x28]
            for (int off = bl1Off + 4; off < bl2Off; off += 4) {
                int ins = u32le(orig, off);
                if (ins == expectStpWide) {
                    if (stpElem0Off >= 0) {
                        return PatchItem.fail("chi", origSha, "存在多处写入 elem[0] 指令，已安全拦截");
                    }
                    stpElem0Off = off;
                } else if (ins == expectZero30) {
                    hasZero30 = true;
                }
            }
            if (stpElem0Off < 0 || !hasZero30) {
                return PatchItem.fail("chi", origSha, "未唯一命中 elem[0] 写入或 transition.begin 清零指令");
            }

            // 5. 在 [bl2Off + 4, bl2Off + 0x38) 窗口内定位位点 4/5/6（transition vector 写入）
            int strBeginOff = -1, strElemOff = -1, stpEndOff = -1;
            int expectStrBegin = 0xF9001800 | (baseReg << 5); // str x0, [xBase, #0x30]
            int expectStpEnd = 0xA9038000 | (baseReg << 5);   // stp x0, x0, [xBase, #0x38]
            int tailEnd = Math.min(scanEnd, bl2Off + 0x38);
            for (int off = bl2Off + 4; off < tailEnd; off += 4) {
                int ins = u32le(orig, off);
                if (ins == expectStrBegin) {
                    strBeginOff = off;
                } else if ((ins & 0xFFFFFFE0) == 0xF8008400) { // str xAny, [x0], #8
                    strElemOff = off;
                } else if (ins == expectStpEnd) {
                    stpEndOff = off;
                    break;
                }
            }
            if (strBeginOff < 0 || strElemOff < 0 || stpEndOff < 0) {
                return PatchItem.fail("chi", origSha, "transition 向量写入指令校验不完整，已安全拦截");
            }

            // 全部 6 处语义位点 100% 校验通过，执行精准最小 6 指令修补
            byte[] out = Arrays.copyOf(orig, orig.length);
            putU32le(out, add40Off,    0x91008000 | endReg);                 // add xEnd, x0, #0x20
            putU32le(out, stpElem0Off, 0xAD000000 | (qT2 << 10) | qT1);      // stp qT1, qT2, [x0, #0]
            putU32le(out, bl2Off,      0xD503201F);                          // nop (skip alloc 8)
            putU32le(out, strBeginOff, 0xD503201F);                          // nop (keep begin=0)
            putU32le(out, strElemOff,  0xD503201F);                          // nop (skip store elem)
            putU32le(out, stpEndOff,   0xD503201F);                          // nop (keep end/cap=0)

            boolean exactKnown = CHI_KNOWN_ORIG_SHA.equals(origSha);
            return PatchItem.success("chi", exactKnown, origSha, out,
                    String.format("%s（0x%x, x%d/x%d, 6 条指令）",
                            exactKnown ? "已知固件精确匹配" : "跨版本语义动态适配成功",
                            add40Off, endReg, baseReg));
        } catch (Exception e) {
            return PatchItem.fail("chi", origSha, "解析异常: " + e.getMessage());
        }
    }

    private static long findStringVa(byte[] data, String s, long[] shAddr, long[] shOff, long[] shSize) {
        byte[] needle = (s + "\0").getBytes(StandardCharsets.US_ASCII);
        int foff = indexOf(data, needle, 0);
        if (foff < 0) return -1;
        for (int i = 0; i < shAddr.length; i++) {
            if (shAddr[i] != 0 && foff >= shOff[i] && foff < shOff[i] + shSize[i]) {
                return shAddr[i] + (foff - shOff[i]);
            }
        }
        return -1;
    }

    private static int vaToFileOffset(long va, long[] shAddr, long[] shOff, long[] shSize) {
        for (int i = 0; i < shAddr.length; i++) {
            if (shAddr[i] != 0 && va >= shAddr[i] && va < shAddr[i] + shSize[i]) {
                return (int) (shOff[i] + (va - shAddr[i]));
            }
        }
        return -1;
    }

    private static long decodeAdrpPage(long va, int insn) {
        long immlo = (insn >>> 29) & 3L;
        long immhi = (insn >>> 5) & 0x7FFFFL;
        long imm = (immhi << 2) | immlo;
        if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
        return (va & ~0xFFFL) + (imm << 12);
    }

    private static long decodeBlTarget(long va, int insn) {
        long imm = insn & 0x3FFFFFFL;
        if ((imm & (1L << 25)) != 0) imm -= (1L << 26);
        return va + (imm << 2);
    }

    private static List<Integer> findAdrpAddXrefs(byte[] data, int startOff, int endOff, long startVa, long targetVa) {
        List<Integer> hits = new ArrayList<>();
        long targetPage = targetVa & ~0xFFFL;
        int targetLo = (int) (targetVa & 0xFFFL);
        int addExpected = 0x91000000 | (targetLo << 10);
        for (int off = startOff; off + 4 <= endOff; off += 4) {
            int ins = u32le(data, off);
            if ((ins & 0xFFFFFC00) == addExpected) {
                int rn = (ins >>> 5) & 31;
                for (int back = 1; back <= 16; back++) {
                    int poff = off - back * 4;
                    if (poff < startOff) break;
                    int prev = u32le(data, poff);
                    if ((prev & 0x9F000000) == 0x90000000 && (prev & 31) == rn) {
                        if (decodeAdrpPage(startVa + (poff - startOff), prev) == targetPage) {
                            hits.add(off);
                        }
                        break;
                    }
                }
            }
        }
        return hits;
    }

    /**
     * 5. 动态增量清理 proj_overlap_config.json 中的 CHI__THIRDPARTY_FEATURE_BY_ACTIVITY，
     *    同时兼容数组 [] 与对象 {}，完整保留新系统其余全部配置字段，并通过 org.json 校验语法合法性。
     */
    public static PatchItem patchOverlapJson(byte[] orig) {
        String origSha = sha256Hex(orig);
        try {
            String text = new String(orig, StandardCharsets.UTF_8);
            JSONObject origObj = new JSONObject(text);
            String keyName = "CHI__THIRDPARTY_FEATURE_BY_ACTIVITY";
            if (!origObj.has(keyName)) {
                return PatchItem.success("overlap", false, origSha, orig,
                        "当前系统无冲突扫码规则，无需修改");
            }
            Object rawVal = origObj.get(keyName);
            boolean isArray = rawVal instanceof org.json.JSONArray;
            boolean isObject = rawVal instanceof JSONObject;
            if (!isArray && !isObject) {
                return PatchItem.fail("overlap", origSha, "目标 JSON 字段类型异常: " + rawVal.getClass().getSimpleName());
            }
            if ((isArray && ((org.json.JSONArray) rawVal).length() == 0)
                    || (isObject && ((JSONObject) rawVal).length() == 0)) {
                return PatchItem.success("overlap", false, origSha, orig,
                        "冲突扫码规则已为空，无需修改");
            }

            String token = "\"" + keyName + "\"";
            int keyPos = text.indexOf(token);
            if (keyPos < 0) {
                return PatchItem.fail("overlap", origSha, "无法定位目标 JSON 键位置");
            }
            int colonPos = text.indexOf(':', keyPos + token.length());
            if (colonPos < 0) {
                return PatchItem.fail("overlap", origSha, "无法定位 JSON 键值分隔符");
            }
            char openCh = isArray ? '[' : '{';
            char closeCh = isArray ? ']' : '}';
            int valStart = text.indexOf(openCh, colonPos + 1);
            if (valStart < 0) {
                return PatchItem.fail("overlap", origSha, "无法定位目标 JSON 起始符 " + openCh);
            }
            int valEnd = findMatchingDelim(text, valStart, openCh, closeCh);
            if (valEnd < 0) {
                return PatchItem.fail("overlap", origSha, "JSON 括号匹配失败");
            }

            String emptyLiteral = isArray ? "[]" : "{}";
            String patchedText = text.substring(0, valStart) + emptyLiteral + text.substring(valEnd + 1);
            JSONObject checkObj = new JSONObject(patchedText);
            boolean emptyOk = isArray
                    ? checkObj.getJSONArray(keyName).length() == 0
                    : checkObj.getJSONObject(keyName).length() == 0;
            if (checkObj.length() != origObj.length() || !emptyOk) {
                return PatchItem.fail("overlap", origSha, "增量编辑后 JSON 结构校验未通过");
            }
            byte[] out = patchedText.getBytes(StandardCharsets.UTF_8);
            return PatchItem.success("overlap", false, origSha, out,
                    "JSON 增量清理成功（保留其余 " + (checkObj.length() - 1) + " 项系统配置）");
        } catch (Exception e) {
            return PatchItem.fail("overlap", origSha, "JSON 解析异常: " + e.getMessage());
        }
    }

    private static int findMatchingDelim(String s, int openIdx, char openCh, char closeCh) {
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                } else if (c == openCh) {
                    depth++;
                } else if (c == closeCh) {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    // ---- 基础二进制 / IO / 哈希工具 ----

    private static boolean isElf64Aarch64(byte[] b) {
        return b.length >= 64
                && b[0] == 0x7F && b[1] == 'E' && b[2] == 'L' && b[3] == 'F'
                && b[4] == 2 && b[5] == 1
                && u16le(b, 0x12) == 183;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        int limit = haystack.length - needle.length;
        outer:
        for (int i = Math.max(0, from); i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static byte[] packU32s(int... vals) {
        byte[] b = new byte[vals.length * 4];
        for (int i = 0; i < vals.length; i++) putU32le(b, i * 4, vals[i]);
        return b;
    }

    private static int u16le(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int u32le(byte[] b, int o) {
        return (b[o] & 0xFF)
                | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16)
                | ((b[o + 3] & 0xFF) << 24);
    }

    private static long u32leUnsigned(byte[] b, int o) {
        return u32le(b, o) & 0xFFFFFFFFL;
    }

    private static long u64le(byte[] b, int o) {
        return u32leUnsigned(b, o) | (u32leUnsigned(b, o + 4) << 32);
    }

    private static void putU32le(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
        b[o + 2] = (byte) ((v >>> 16) & 0xFF);
        b[o + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static String readCString(byte[] b, int off) {
        if (off < 0 || off >= b.length) return "";
        int end = off;
        while (end < b.length && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.US_ASCII);
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(64);
            for (byte x : d) {
                sb.append(Character.forDigit((x >> 4) & 0xF, 16));
                sb.append(Character.forDigit(x & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static byte[] readAllBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length(), 8 * 1024 * 1024))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    public static void writeAllBytes(File f, byte[] data) throws IOException {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        }
        if (f.exists() && !f.delete()) {
            throw new IOException("无法覆盖文件: " + f.getAbsolutePath());
        }
        if (!tmp.renameTo(f)) {
            throw new IOException("原子重命名失败: " + f.getAbsolutePath());
        }
    }
}
