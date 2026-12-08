package com.alhatami.romdumper;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class MainActivity extends Activity {

    private EditText etOutputDir;
    private EditText etThreads;
    private CheckBox cbTurboStore;
    private CheckBox cbCreateZip;
    private Button btnStartDump;
    private ProgressBar progressBar;
    private TextView tvStatus;
    private TextView tvLog;

    private volatile boolean isRunning = false;
    private ExecutorService dumpExecutor;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etOutputDir = findViewById(R.id.etOutputDir);
        etThreads = findViewById(R.id.etThreads);
        cbTurboStore = findViewById(R.id.cbTurboStore);
        cbCreateZip = findViewById(R.id.cbCreateZip);
        btnStartDump = findViewById(R.id.btnStartDump);
        progressBar = findViewById(R.id.progressBar);
        tvStatus = findViewById(R.id.tvStatus);
        tvLog = findViewById(R.id.tvLog);

        File defaultOut = new File(Environment.getExternalStorageDirectory(), "RomDump");
        etOutputDir.setText(defaultOut.getAbsolutePath());
        etThreads.setText("4");
        cbTurboStore.setChecked(true);
        cbCreateZip.setChecked(true);

        btnStartDump.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!isRunning) {
                    startDumpProcess();
                } else {
                    appendLog("Process is already running...");
                }
            }
        });
    }

    private void startDumpProcess() {
        final String outDirPath = etOutputDir.getText().toString().trim();
        if (TextUtils.isEmpty(outDirPath)) {
            appendLog("Error: Output directory cannot be empty.");
            return;
        }

        int threadCount = 4;
        try {
            threadCount = Integer.parseInt(etThreads.getText().toString().trim());
            if (threadCount < 1) {
                threadCount = 1;
            } else if (threadCount > 16) {
                threadCount = 16;
            }
        } catch (NumberFormatException e) {
            threadCount = 4;
        }

        final int finalThreads = threadCount;
        final boolean turboStore = cbTurboStore.isChecked();
        final boolean createZip = cbCreateZip.isChecked();

        isRunning = true;
        setUiRunning(true);
        tvLog.setText("");
        updateStatus("Checking root access...");
        appendLog("Starting ROM dump task...");

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String rootCheck = runRootCommand("id");
                    if (rootCheck == null || !rootCheck.contains("uid=0")) {
                        appendLog("Error: Root privileges (uid=0) not available.");
                        updateStatus("Root check failed");
                        finishProcess();
                        return;
                    }
                    appendLog("Root access confirmed (uid=0).");

                    String partsDir = findPartitionsDirectory();
                    if (partsDir == null) {
                        appendLog("Error: Could not locate /dev/block/by-name or /dev/block/bootdevice/by-name.");
                        updateStatus("Partition path not found");
                        finishProcess();
                        return;
                    }
                    appendLog("Using partitions directory: " + partsDir);

                    List<String> partitions = listPartitions(partsDir);
                    if (partitions.isEmpty()) {
                        appendLog("Error: No partitions found inside " + partsDir);
                        updateStatus("No partitions found");
                        finishProcess();
                        return;
                    }
                    appendLog("Found " + partitions.size() + " partitions.");

                    String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                    File sessionDir = new File(outDirPath, "dump_" + Build.DEVICE + "_" + timestamp);
                    if (!sessionDir.exists() && !sessionDir.mkdirs()) {
                        String mkdirRes = runRootCommand("mkdir -p \"" + sessionDir.getAbsolutePath() + "\" && chmod 777 \"" + sessionDir.getAbsolutePath() + "\"");
                        if (mkdirRes == null && !sessionDir.exists()) {
                            appendLog("Error: Failed to create output directory: " + sessionDir.getAbsolutePath());
                            updateStatus("Output directory error");
                            finishProcess();
                            return;
                        }
                    }

                    writeDeviceMetadata(sessionDir, partsDir, partitions.size());

                    dumpExecutor = Executors.newFixedThreadPool(finalThreads);
                    List<Future<?>> futures = new ArrayList<Future<?>>();
                    final int total = partitions.size();
                    final int[] completed = new int[]{0};

                    for (final String partName : partitions) {
                        Future<?> f = dumpExecutor.submit(new Runnable() {
                            @Override
                            public void run() {
                                String sourcePath = partsDir + "/" + partName;
                                File outImg = new File(sessionDir, partName + ".img");
                                String cmd = "dd if=\"" + sourcePath + "\" of=\"" + outImg.getAbsolutePath() + "\" bs=8M 2>/dev/null || dd if=\"" + sourcePath + "\" of=\"" + outImg.getAbsolutePath() + "\" bs=4M";
                                runRootCommand(cmd);
                                runRootCommand("chmod 666 \"" + outImg.getAbsolutePath() + "\"");

                                synchronized (completed) {
                                    completed[0]++;
                                    final int done = completed[0];
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            progressBar.setIndeterminate(false);
                                            progressBar.setMax(total);
                                            progressBar.setProgress(done);
                                            tvStatus.setText("Dumping partitions: " + done + " / " + total);
                                        }
                                    });
                                }
                                appendLog("Dumped: " + partName + ".img");
                            }
                        });
                        futures.add(f);
                    }

                    for (Future<?> f : futures) {
                        f.get();
                    }

                    if (createZip) {
                        updateStatus("Creating ZIP archive...");
                        File zipFile = new File(outDirPath, sessionDir.getName() + ".zip");
                        createZipArchive(sessionDir, zipFile, turboStore);
                        appendLog("ZIP created: " + zipFile.getAbsolutePath());
                    }

                    updateStatus("Dump completed successfully.");
                    appendLog("All tasks finished.");
                } catch (Exception e) {
                    appendLog("Exception: " + e.getMessage());
                    updateStatus("Process failed");
                } finally {
                    if (dumpExecutor != null) {
                        dumpExecutor.shutdownNow();
                    }
                    finishProcess();
                }
            }
        }).start();
    }

    private String findPartitionsDirectory() {
        String[] candidates = new String[]{
                "/dev/block/by-name",
                "/dev/block/bootdevice/by-name",
                "/dev/block/platform/soc/by-name"
        };
        for (String path : candidates) {
            String check = runRootCommand("[ -d \"" + path + "\" ] && ls -L \"" + path + "\" | head -n 1");
            if (check != null && !check.trim().isEmpty()) {
                return path;
            }
        }
        return null;
    }

    private List<String> listPartitions(String partsDir) {
        List<String> result = new ArrayList<String>();
        String rawList = runRootCommand("ls -L \"" + partsDir + "\"");
        if (rawList == null || rawList.trim().isEmpty()) {
            return result;
        }
        String[] lines = rawList.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private void writeDeviceMetadata(File sessionDir, String partsDir, int partCount) {
        File metaFile = new File(sessionDir, "device_info.txt");
        StringBuilder metaBuilder = new StringBuilder();
        metaBuilder.append("Manufacturer: ").append(Build.MANUFACTURER).append("\n");
        metaBuilder.append("Brand: ").append(Build.BRAND).append("\n");
        metaBuilder.append("Model: ").append(Build.MODEL).append("\n");
        metaBuilder.append("Device: ").append(Build.DEVICE).append("\n");
        metaBuilder.append("Android Release: ").append(Build.VERSION.RELEASE).append("\n");
        metaBuilder.append("SDK Int: ").append(Build.VERSION.SDK_INT).append("\n");
        metaBuilder.append("Partitions Dir: ").append(partsDir).append("\n");
        metaBuilder.append("Partition Count: ").append(partCount).append("\n");

        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(metaFile);
            fos.write(metaBuilder.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
            appendLog("Saved metadata: " + metaFile.getName());
        } catch (IOException e) {
            appendLog("Warning: Could not write device_info.txt: " + e.getMessage());
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void createZipArchive(File sourceFolder, File zipFile, boolean storeOnly) throws IOException {
        File[] files = sourceFolder.listFiles();
        if (files == null) {
            return;
        }
        ZipOutputStream zos = null;
        try {
            zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(zipFile)));
            if (storeOnly) {
                zos.setLevel(0);
            } else {
                zos.setLevel(6);
            }

            byte[] buffer = new byte[65536];
            for (File f : files) {
                if (f.isFile()) {
                    ZipEntry entry = new ZipEntry(f.getName());
                    zos.putNextEntry(entry);

                    BufferedInputStream bis = null;
                    try {
                        bis = new BufferedInputStream(new FileInputStream(f), 65536);
                        int read;
                        while ((read = bis.read(buffer)) != -1) {
                            zos.write(buffer, 0, read);
                        }
                    } finally {
                        if (bis != null) {
                            bis.close();
                        }
                    }
                    zos.closeEntry();
                }
            }
            zos.finish();
            zos.flush();
        } finally {
            if (zos != null) {
                try {
                    zos.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private String runRootCommand(String command) {
        Process process = null;
        DataOutputStream os = null;
        BufferedReader reader = null;
        StringBuilder output = new StringBuilder();
        try {
            process = Runtime.getRuntime().exec("su");
            os = new DataOutputStream(process.getOutputStream());
            os.writeBytes(command + "\n");
            os.writeBytes("exit\n");
            os.flush();

            reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
            }
            process.waitFor();
            return output.toString().trim();
        } catch (Exception e) {
            return null;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                }
            }
            if (os != null) {
                try {
                    os.close();
                } catch (IOException ignored) {
                }
            }
            if (process != null) {
                process.destroy();
            }
        }
    }

    private void updateStatus(final String status) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                tvStatus.setText(status);
            }
        });
    }

    private void appendLog(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                tvLog.append(text + "\n");
            }
        });
    }

    private void setUiRunning(final boolean running) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                btnStartDump.setEnabled(!running);
                etOutputDir.setEnabled(!running);
                etThreads.setEnabled(!running);
                cbTurboStore.setEnabled(!running);
                cbCreateZip.setEnabled(!running);
                progressBar.setIndeterminate(running);
            }
        });
    }

    private void finishProcess() {
        isRunning = false;
        setUiRunning(false);
    }
}