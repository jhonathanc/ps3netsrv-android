package com.jhonju.ps3netsrv;

import android.widget.CompoundButton;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.jhonju.ps3netsrv.app.BenchmarkActivity;
import com.jhonju.ps3netsrv.app.SettingsService;
import com.jhonju.ps3netsrv.server.benchmark.BenchmarkMonitor;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public final class BenchmarkActivityTest {
    @Test
    public void publishSettingSurvivesRecreation() {
        boolean previous = SettingsService.isBenchmarkEnabled();
        SettingsService.setBenchmarkEnabled(false);
        try (ActivityScenario<BenchmarkActivity> scenario = ActivityScenario.launch(BenchmarkActivity.class)) {
            scenario.onActivity(activity -> activity.findViewById(R.id.benchmark_enabled).performClick());
            assertTrue(SettingsService.isBenchmarkEnabled());
            scenario.recreate();
            scenario.onActivity(activity -> {
                CompoundButton toggle = activity.findViewById(R.id.benchmark_enabled);
                assertTrue(toggle.isChecked());
            });
        } finally {
            SettingsService.setBenchmarkEnabled(previous);
        }
    }

    @Test
    public void closedMountReportsDiscAndSyntheticPayloadsSeparately() {
        BenchmarkMonitor monitor = BenchmarkMonitor.getInstance();
        BenchmarkMonitor.Session session = monitor.open("192.0.2.1");
        long start = System.nanoTime() - TimeUnit.SECONDS.toNanos(1);
        session.record(start, System.nanoTime(), 1_010_000, 1_000_000);
        monitor.close(session);

        try (ActivityScenario<BenchmarkActivity> scenario = ActivityScenario.launch(BenchmarkActivity.class)) {
            scenario.onActivity(activity -> {
                TextView testData = activity.findViewById(R.id.benchmark_test_data);
                TextView mountData = activity.findViewById(R.id.benchmark_mount_data);
                assertEquals(activity.getString(R.string.benchmark_megabytes, 1.0), testData.getText().toString());
                assertEquals(activity.getString(R.string.benchmark_kilobytes, 10.0), mountData.getText().toString());
                assertTrue(activity.findViewById(R.id.benchmark_share).isEnabled());
            });
        }
    }
}
