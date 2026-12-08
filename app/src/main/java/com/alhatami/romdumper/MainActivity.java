package com.alhatami.romdumper;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class MainActivity extends AppCompatActivity {

    private TextView tvDeviceInfo, tvRootStatus, tvLog;
    private CheckBox cbIncludeSuper, cbIncludeMeta, cbFastStore;
    private Button btnStartDump;
    private ProgressBar progressBar;
    private boolean hasRoot = false;

    private final List<String> EXCLUDED_PARTITIONS = Arrays.asList(
            "userdata", "cache"
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvDeviceInfo = findViewById(R.id.tvDeviceInfo);
        tvRootStatus = findViewById(R.id.tvRootStatus);
        tvLog = findViewById(R.id.tvLog);
        cbIncludeSuper = findViewById(R.id.cbIncludeSuper);
        cbIncludeMeta = findViewById(R.id.cbIncludeMeta);
        cbFastStore = findViewById(R.id.cbFastStore);
        btnStartDump = findViewById(R.id.btnStartDump);
        progressBar = findViewById(R.id.progressBar);

        cbIncludeSuper.setChecked(true);
        cbIncludeMeta.setChecked(true);
        cbFastStore.setChecked(true);

        String devSummary = "الجهاز: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ") | Android " + Build.VERSION.RELEASE;
        tvDeviceInfo.setText(devSummary);

        checkStoragePermission();
        checkRootAccess();

        btnStartDump.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!hasRoot) {
                    Toast.makeText(MainActivity.this, "فعّل الروت المؤقت وامنح الصلاحية في KernelSU أولاً", Toast.LENGTH_LONG).show();
                    checkRootAccess();
                    return;
                }
                startTurboDumpProcess(
                        cbIncludeSuper.isChecked(),
                        cbIncludeMeta.isChecked(),
                        cbFastStore.isChecked()
                );
            }
        });
    }

    private void checkStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivity(intent);
                }
            }
        }
    }

    private long getAvailableGB(File path) {
        StatFs stat = new StatFs(path.getPath());
        long bytesAvailable = stat.getAvailableBytes();
        return bytesAvailable / (1024L * 1024L * 1024L);
    }

    private void checkRootAccess() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String result = runRootCommand("id");
                hasRoot = result != null && result.contains("uid=0");
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (hasRoot) {
                            tvRootStatus.setText("حالة الروت: متصل (Root uid=0 - Turbo Ready)");
                            appendLog("[+] صلاحية Root مفعلة (uid=0).");
                        } else {
                            tvRootStatus.setText("حالة الروت: غير مفعل (تحقق من مدير الروت)");
                            appendLog("[-] لم يتم الحصول على صلاحية Root.");
                        }
                    }
                });
            }
        }).start();
    }

    private String detectPartitionsDirectory() {
        String[] candidates = {
                "/dev/block/by-name",
                "/dev/block/bootdevice/by-name",
                "/dev/block/platform/bootdevice/by-name"
        };
        for (String path : candidates) {
            String check = runRootCommand("[ -d "" + path + "" ] && ls "" + path + "" | head -n 1");
            if (check != null && !check.trim().isEmpty()) {
                return path;
            }
        }

        String found = runRootCommand("find /dev/block -maxdepth 5 -name by-name -type d 2>/dev/null | head -n 1");
        if (found != null && !found.trim().isEmpty()) {
            return found.trim();
        }
        return null;
    }

    private void startTurboDumpProcess(final boolean includeSuper, final boolean includeMeta, final boolean fastStore) {
        btnStartDump.setEnabled(false);
        progressBar.setVisibility(View.VISIBLE);

        new Thread(new Runnable() {
            @Override
            public void run() {
                long startTimeMs = System.currentTimeMillis();
                ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    File baseDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Full_ROM_Dump");
                    File tempDir = new File(baseDir, "raw_parts");
                    if (!tempDir.exists()) tempDir.mkdirs();

                    long freeGB = getAvailableGB(baseDir);
                    appendLog("[i] المساحة الحرة المتاحة: ~" + freeGB + " GB");
                    if (includeSuper && freeGB < 10) {
                        appendLog("[!] تحذير: قد لا تكفي المساحة الحرة إذا كان قسم super ضخماً.");
                    }

                    appendLog("[*] جاري البحث التلقائي عن مسار الأقسام...");
                    final String partsDir = detectPartitionsDirectory();
                    String rawList = null;

                    if (partsDir != null) {
                        appendLog("[+] تم العثور على مجلد الأقسام: " + partsDir);
                        rawList = runRootCommand("ls -L "" + partsDir + """);
                    } else {
                        appendLog("[!] لم يتم العثور على by-name، استخدام /proc/partitions...");
                        rawList = runRootCommand("awk 'NR>2 {print $4}' /proc/partitions");
                    }

                    if (rawList == null || rawList.trim().isEmpty()) {
                        appendLog("[!] تعذر الوصول إلى أي أقسام على هذا الجهاز.");
                        finishUI();
                        return;
                    }

                    String[] parts = rawList.trim().split("\s+");
                    final List<File> dumpedFiles = new ArrayList<>();
                    final StringBuilder metaBuilder = new StringBuilder();
                    metaBuilder.append("Manufacturer: ").append(Build.MANUFACTURER).append("
");
                    metaBuilder.append("Model: ").append(Build.MODEL).append("
");
                    metaBuilder.append("Device: ").append(Build.DEVICE).append("
");
                    metaBuilder.append("Product: ").append(Build.PRODUCT).append("
");
                    metaBuilder.append("Android Version: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")
");
                    metaBuilder.append("Partitions Dir: ").append(partsDir != null ? partsDir : "/dev/block/").append("

");

                    File superPartFile = null;
                    List<Future<File>> futures = new ArrayList<>();

                    for (String part : parts) {
                        if (part == null || part.trim().isEmpty()) continue;
                        final String cleanPart = part.trim();
                        String lower = cleanPart.toLowerCase(Locale.ROOT);

                        if (EXCLUDED_PARTITIONS.contains(lower)) {
                            appendLog("[-] استبعاد: " + cleanPart);
                            continue;
                        }

                        if (lower.equals("super")) {
                            if (!includeSuper) {
                                appendLog("[-] تخطي super بناءً على اختيارك.");
                                continue;
                            }
                            superPartFile = new File(tempDir, cleanPart + ".img");
                            continue;
                        }

                        final File outImg = new File(tempDir, cleanPart + ".img");
                        final String sourcePath = (partsDir != null) ? (partsDir + "/" + cleanPart) : ("/dev/block/" + cleanPart);

                        futures.add(pool.submit(new Callable<File>() {
                            @Override
                            public File call() {
                                appendLog("[⚡] سحب سريع: " + cleanPart);
                                String cmd = "dd if="" + sourcePath + "" of="" + outImg.getAbsolutePath() + "" bs=8M 2>/dev/null || dd if="" + sourcePath + "" of="" + outImg.getAbsolutePath() + "" bs=4M";
                                runRootCommand(cmd);

                                if (outImg.exists() && outImg.length() > 0) {
                                    long sizeMB = outImg.length() / (1024L * 1024L);
                                    appendLog("[+] اكتمل " + cleanPart + ".img (" + sizeMB + " MB)");
                                    synchronized (metaBuilder) {
                                        metaBuilder.append(cleanPart).append(".img -> ").append(outImg.length()).append(" bytes
");
                                    }
                                    return outImg;
                                } else {
                                    if (outImg.exists()) outImg.delete();
                                    return null;
                                }
                            }
                        }));
                    }

                    for (Future<File> future : futures) {
                        File res = future.get();
                        if (res != null) {
                            dumpedFiles.add(res);
                        }
                    }

                    if (superPartFile != null) {
                        String superSource = (partsDir != null) ? (partsDir + "/super") : "/dev/block/super";
                        appendLog("[⚡⚡] جاري سحب قسم super الضخم بأقصى سرعة (bs=16M)...");
                        String superCmd = "dd if="" + superSource + "" of="" + superPartFile.getAbsolutePath() + "" bs=16M 2>/dev/null || dd if="" + superSource + "" of="" + superPartFile.getAbsolutePath() + "" bs=8M";
                        runRootCommand(superCmd);

                        if (superPartFile.exists() && superPartFile.length() > 0) {
                            dumpedFiles.add(superPartFile);
                            long superMB = superPartFile.length() / (1024L * 1024L);
                            appendLog("[+] اكتمل super.img (" + superMB + " MB)");
                            metaBuilder.append("super.img -> ").append(superPartFile.length()).append(" bytes
");
                        } else {
                            if (superPartFile.exists()) superPartFile.delete();
                            appendLog("[!] تعذر سحب super.img");
                        }
                    }

                    if (dumpedFiles.isEmpty()) {
                        appendLog("[!] لم يتم استخراج أي ملفات صالحة.");
                        finishUI();
                        return;
                    }

                    if (includeMeta) {
                        File metaFile = new File(tempDir, "device_info.txt");
                        try (FileOutputStream mos = new FileOutputStream(metaFile)) {
                            mos.write(metaBuilder.toString().getBytes(StandardCharsets.UTF_8));
                        }
                        if (metaFile.exists() && metaFile.length() > 0) {
                            dumpedFiles.add(metaFile);
                        }
                    }

                    String safeModel = Build.MODEL.replaceAll("[^a-zA-Z0-9_-]", "_");
                    String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
                    File zipFile = new File(baseDir, "ROM_TURBO_" + safeModel + "_" + timeStamp + ".zip");
                    appendLog("[⚡] جاري حزم " + dumpedFiles.size() + " ملف في ZIP بسرعة توربو: " + zipFile.getName());

                    zipFilesTurbo(dumpedFiles, zipFile, fastStore);

                    for (File f : dumpedFiles) {
                        f.delete();
                    }
                    tempDir.delete();

                    long elapsedSec = (System.currentTimeMillis() - startTimeMs) / 1000L;
                    long zipSizeMB = zipFile.length() / (1024L * 1024L);
                    appendLog("[✓] تم إنشاء الروم المضغوط بنجاح (" + zipSizeMB + " MB) خلال " + elapsedSec + " ثانية!");
                    appendLog("[✓] المسار: " + zipFile.getAbsolutePath());

                } catch (Exception e) {
                    appendLog("[خطأ] " + e.getMessage());
                } finally {
                    pool.shutdownNow();
                    finishUI();
                }
            }
        }).start();
    }

    private void zipFilesTurbo(List<File> files, File zipFile, boolean fastStore) throws Exception {
        byte[] buffer = new byte[524288];
        FileOutputStream fos = new FileOutputStream(zipFile);
        BufferedOutputStream bos = new BufferedOutputStream(fos, 524288);
        ZipOutputStream zos = new ZipOutputStream(bos);
        try {
            zos.setMethod(fastStore ? ZipOutputStream.STORED : ZipOutputStream.DEFLATED);
            if (!fastStore) {
                zos.setLevel(1);
            }

            for (File file : files) {
                appendLog("[ZIP] حزم: " + file.getName());
                ZipEntry entry = new ZipEntry(file.getName());

                if (fastStore) {
                    long fileSize = file.length();
                    entry.setSize(fileSize);
                    entry.setCompressedSize(fileSize);
                    entry.setCrc(computeCrc32Fast(file, buffer));
                }

                zos.putNextEntry(entry);

                FileInputStream fis = new FileInputStream(file);
                BufferedInputStream bis = new BufferedInputStream(fis, 524288);
                try {
                    int len;
                    while ((len = bis.read(buffer)) > 0) {
                        zos.write(buffer, 0, len);
                    }
                    zos.closeEntry();
                } finally {
                    bis.close();
                }
            }
        } finally {
            zos.close();
        }
    }

    private long computeCrc32Fast(File file, byte[] buffer) throws Exception {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        FileInputStream fis = new FileInputStream(file);
        BufferedInputStream bis = new BufferedInputStream(fis, 524288);
        try {
            int len;
            while ((len = bis.read(buffer)) > 0) {
                crc.update(buffer, 0, len);
            }
        } finally {
            bis.close();
        }
        return crc.getValue();
    }

    private String runRootCommand(String command) {
        StringBuilder output = new StringBuilder();
        try {
            Process process = Runtime.getRuntime().exec("su");
            DataOutputStream os = new DataOutputStream(process.getOutputStream());
            os.writeBytes(command + "
");
            os.writeBytes("exit
");
            os.flush();

            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("
");
            }
            process.waitFor();
        } catch (Exception e) {
            return null;
        }
        return output.toString();
    }

    private void appendLog(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                tvLog.append(text + "
");
            }
        });
    }

    private void finishUI() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                btnStartDump.setEnabled(true);
                progressBar.setVisibility(View.GONE);
            }
        });
    }
}