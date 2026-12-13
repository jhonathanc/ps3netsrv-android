package com.jhonju.ps3netsrv.app;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.app.utils.LocaleHelper;
import com.jhonju.ps3netsrv.databinding.ActivityBenchmarkBinding;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkDisc;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkMonitor;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkMonitor.Snapshot;

import java.text.NumberFormat;
import java.util.Collections;
import java.util.List;

public final class BenchmarkActivity extends AppCompatActivity {
    private static final long REFRESH_MS = 1_000;
    private static final double REFERENCE_MBPS = 72;
    private static final long LATEST_MOUNT = -1;
    private static final String SELECTED_MOUNT = "selected_benchmark_mount";
    private static final String HISTORY_TOKEN = "benchmark_history_token";
    private static final long PROCESS_TOKEN = SystemClock.elapsedRealtime();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private ActivityBenchmarkBinding binding;
    private List<Snapshot> snapshots = Collections.emptyList();
    private Snapshot selectedSnapshot;
    private NumberFormat percentFormat;
    private long selectedMount = LATEST_MOUNT;
    private boolean assetsAvailable;
    private boolean visible;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.onAttach(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityBenchmarkBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        setSupportActionBar(binding.toolbar);
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        setTitle(R.string.benchmark_title);

        if (savedInstanceState != null && savedInstanceState.getLong(HISTORY_TOKEN, -1) == PROCESS_TOKEN) {
            selectedMount = savedInstanceState.getLong(SELECTED_MOUNT, LATEST_MOUNT);
        }
        percentFormat = NumberFormat.getPercentInstance();
        percentFormat.setMinimumFractionDigits(2);
        percentFormat.setMaximumFractionDigits(2);

        assetsAvailable = BenchmarkDisc.isAvailable(this);
        binding.benchmarkEnabled.setSaveEnabled(false);
        binding.benchmarkEnabled.setEnabled(assetsAvailable);
        binding.benchmarkEnabled.setChecked(assetsAvailable && SettingsService.isBenchmarkEnabled());
        binding.benchmarkEnabled.setOnCheckedChangeListener((button, enabled) -> {
            if (SettingsService.isBenchmarkEnabled() != enabled) {
                SettingsService.setBenchmarkEnabled(enabled);
                refresh();
            }
        });
        binding.benchmarkDiscPath.setText(BenchmarkDisc.PATH);
        binding.benchmarkDiscPath.setVisibility(assetsAvailable ? View.VISIBLE : View.GONE);
        binding.benchmarkSession.setOnClickListener(view -> selectMount());
        binding.benchmarkShare.setOnClickListener(view -> share());
        PS3NetService.getState().observe(this, state -> refresh());
    }

    @Override
    protected void onStart() {
        super.onStart();
        binding.benchmarkEnabled.setChecked(assetsAvailable && SettingsService.isBenchmarkEnabled());
        visible = true;
        refresh();
    }

    @Override
    protected void onStop() {
        visible = false;
        handler.removeCallbacks(refresh);
        super.onStop();
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putLong(SELECTED_MOUNT, selectedMount);
        outState.putLong(HISTORY_TOKEN, PROCESS_TOKEN);
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        if (!visible) return;
        snapshots = BenchmarkMonitor.getInstance().snapshots();

        int activeCount = 0;
        Snapshot latestActive = null;
        Snapshot latestTransfer = null;
        Snapshot latestMeasured = null;
        selectedSnapshot = null;
        for (Snapshot snapshot : snapshots) {
            if (snapshot.id == selectedMount) selectedSnapshot = snapshot;
            if (latestMeasured == null && snapshot.syntheticBytes > 0) latestMeasured = snapshot;
            if (snapshot.active) {
                activeCount++;
                if (latestActive == null) latestActive = snapshot;
                if (latestTransfer == null && snapshot.instantaneousMbps > 0) latestTransfer = snapshot;
            }
        }
        if (selectedSnapshot == null && !snapshots.isEmpty()) {
            selectedMount = LATEST_MOUNT;
            if (latestTransfer != null) selectedSnapshot = latestTransfer;
            else if (latestActive != null) selectedSnapshot = latestActive;
            else selectedSnapshot = latestMeasured == null ? snapshots.get(0) : latestMeasured;
        }
        boolean enabled = assetsAvailable && binding.benchmarkEnabled.isChecked();
        boolean running = PS3NetService.getState().getValue().status == ServerState.Status.RUNNING;
        binding.benchmarkStatus.setText(statusMessage(enabled, running, activeCount, latestTransfer != null));
        binding.benchmarkActiveCount.setText(getResources().getQuantityString(
                R.plurals.benchmark_active_count, activeCount, activeCount));
        binding.benchmarkSession.setEnabled(selectedSnapshot != null);
        binding.benchmarkSession.setText(selectedSnapshot == null
                ? getString(R.string.benchmark_no_mounts) : mountLabel(selectedSnapshot));
        renderMetrics(selectedSnapshot);
        if (activeCount > 0 || enabled && running) handler.postDelayed(refresh, REFRESH_MS);
    }

    @StringRes
    private int statusMessage(boolean enabled, boolean running, int activeCount, boolean transferring) {
        if (!assetsAvailable) return R.string.benchmark_unavailable;
        if (!enabled) return activeCount == 0 ? R.string.benchmark_hidden : R.string.benchmark_hidden_active;
        if (!running) return R.string.benchmark_start_server;
        if (transferring) return R.string.benchmark_sending;
        if (activeCount > 0) return R.string.benchmark_mounted;
        return R.string.benchmark_ready;
    }

    private void renderMetrics(Snapshot snapshot) {
        String dash = getString(R.string.benchmark_no_measurement);
        boolean hasData = snapshot != null && snapshot.syntheticBytes > 0;
        boolean live = hasData && snapshot.active;
        binding.benchmarkCurrentMbps.setText(live ? mbps(snapshot.instantaneousMbps) : dash);
        binding.benchmarkCurrentMegabytes.setText(live ? megabytesPerSecond(snapshot.instantaneousMbps) : dash);
        binding.benchmarkAverage.setText(hasData ? mbps(snapshot.averageMbps) : dash);
        binding.benchmarkAverageMegabytes.setText(hasData ? megabytesPerSecond(snapshot.averageMbps) : dash);
        binding.benchmarkMinimum.setText(hasData ? mbps(snapshot.minMbps) : dash);
        binding.benchmarkMaximum.setText(hasData ? mbps(snapshot.maxMbps) : dash);
        binding.benchmarkTestData.setText(snapshot == null ? dash : byteCount(snapshot.syntheticBytes));
        binding.benchmarkMountData.setText(snapshot == null ? dash : byteCount(snapshot.mountBytes));
        binding.benchmarkElapsed.setText(hasData ? duration(snapshot.elapsedSeconds) : dash);
        binding.benchmarkGraph.setSamples(snapshot == null ? Collections.emptyList() : snapshot.samplesMbps);
        binding.benchmarkComparisonDelta.setText(hasData ? difference(snapshot.averageMbps) : dash);
        binding.benchmarkComparisonEquivalent.setVisibility(hasData ? View.VISIBLE : View.GONE);
        if (hasData) binding.benchmarkComparisonEquivalent.setText(equivalent(snapshot.averageMbps));
        binding.benchmarkShare.setEnabled(snapshot != null);
    }

    private void selectMount() {
        if (snapshots.isEmpty()) return;
        List<Snapshot> shown = snapshots;
        String[] labels = new String[shown.size() + 1];
        labels[0] = getString(R.string.benchmark_latest_mount);
        int checked = 0;
        for (int i = 0; i < shown.size(); i++) {
            Snapshot snapshot = shown.get(i);
            labels[i + 1] = mountLabel(snapshot);
            if (selectedMount == snapshot.id) checked = i + 1;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.benchmark_mount_history)
                .setSingleChoiceItems(labels, checked, (dialog, selection) -> {
                    selectedMount = selection == 0 ? LATEST_MOUNT : shown.get(selection - 1).id;
                    dialog.dismiss();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String mountLabel(Snapshot snapshot) {
        return getString(snapshot.active ? R.string.benchmark_mount_open : R.string.benchmark_mount_closed,
                snapshot.clientAddress, snapshot.id);
    }

    private String mbps(double speed) {
        return getString(R.string.benchmark_mbps, speed);
    }

    private String megabytesPerSecond(double speed) {
        return getString(R.string.benchmark_megabytes_second, speed / 8);
    }

    private String byteCount(long bytes) {
        if (bytes >= 1_000_000_000) return getString(R.string.benchmark_gigabytes, bytes / 1e9);
        if (bytes >= 1_000_000 || bytes == 0) return getString(R.string.benchmark_megabytes, bytes / 1e6);
        return getString(R.string.benchmark_kilobytes, bytes / 1e3);
    }

    private String duration(double elapsedSeconds) {
        long seconds = (long) elapsedSeconds;
        return getString(R.string.benchmark_time, seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    private String difference(double speed) {
        String delta = percentFormat.format((speed - REFERENCE_MBPS) / REFERENCE_MBPS);
        return getString(R.string.benchmark_difference,
                speed > REFERENCE_MBPS ? "+" + delta : delta);
    }

    private String equivalent(double speed) {
        return getString(R.string.benchmark_equivalent, speed / (REFERENCE_MBPS / 2));
    }

    private void share() {
        Snapshot snapshot = selectedSnapshot;
        if (snapshot == null) return;
        StringBuilder report = new StringBuilder(getString(R.string.benchmark_title))
                .append('\n').append(mountLabel(snapshot))
                .append('\n').append(getString(R.string.benchmark_throughput));
        appendMetric(report, R.string.benchmark_test_data,
                getString(R.string.benchmark_bytes, snapshot.syntheticBytes));
        appendMetric(report, R.string.benchmark_mount_data,
                getString(R.string.benchmark_bytes, snapshot.mountBytes));
        if (snapshot.syntheticBytes > 0) {
            appendMetric(report, R.string.benchmark_elapsed, duration(snapshot.elapsedSeconds));
            appendMetric(report, R.string.benchmark_average,
                    mbps(snapshot.averageMbps) + " / " + megabytesPerSecond(snapshot.averageMbps));
            appendMetric(report, R.string.benchmark_minimum, mbps(snapshot.minMbps));
            appendMetric(report, R.string.benchmark_maximum, mbps(snapshot.maxMbps));
            report.append('\n').append(difference(snapshot.averageMbps)).append('\n')
                    .append(equivalent(snapshot.averageMbps));
        }
        report.append("\n\n").append(getString(R.string.benchmark_reference))
                .append('\n').append(getString(R.string.benchmark_comparison_note));
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.benchmark_title))
                .putExtra(Intent.EXTRA_TEXT, report.toString());
        startActivity(Intent.createChooser(send, getString(R.string.benchmark_share)));
    }

    private void appendMetric(StringBuilder report, @StringRes int label, String value) {
        report.append('\n').append(getString(label)).append("  ").append(value);
    }
}
