package com.jhonju.ps3netsrv;

import android.content.Context;
import android.os.SystemClock;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.jhonju.ps3netsrv.app.SettingsActivity;
import com.jhonju.ps3netsrv.app.SettingsService;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class SettingsFolderAvailabilityTest {
    @Test
    public void unavailableFolderStaysSharedAndRecoversWhenSettingsResume() {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File readable = new File(app.getCacheDir(), "share-" + UUID.randomUUID());
        assertTrue(readable.mkdir());
        File missing = new File(readable, "removable");
        List<String> previousShares = SettingsService.getFolders();
        List<String> testShares = new ArrayList<>(previousShares);
        testShares.add(readable.getAbsolutePath());
        testShares.add(missing.getAbsolutePath());
        SettingsService.setFolders(testShares);

        try (ActivityScenario<SettingsActivity> scenario = ActivityScenario.launch(SettingsActivity.class)) {
            int readableRow = previousShares.size();
            int missingRow = readableRow + 1;
            awaitFolderLabel(scenario, missingRow, missing.getAbsolutePath(), true);
            awaitFolderLabel(scenario, readableRow, readable.getAbsolutePath(), false);
            scenario.onActivity(activity -> activity.findViewById(R.id.btnSave).performClick());
            assertEquals(testShares, SettingsService.getFolders());
            awaitFolderLabel(scenario, missingRow, missing.getAbsolutePath(), true);

            scenario.moveToState(Lifecycle.State.CREATED);
            assertTrue(missing.mkdir());
            scenario.moveToState(Lifecycle.State.RESUMED);
            awaitFolderLabel(scenario, missingRow, missing.getAbsolutePath(), false);
        } finally {
            SettingsService.setFolders(previousShares);
            missing.delete();
            readable.delete();
        }
    }

    private void awaitFolderLabel(ActivityScenario<SettingsActivity> scenario, int index, String path,
                                  boolean unavailable) {
        AtomicReference<String> expected = new AtomicReference<>();
        AtomicReference<String> displayed = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            scenario.onActivity(activity -> {
                expected.set(unavailable ? activity.getString(R.string.shared_folder_unavailable, path) : path);
                LinearLayout rows = activity.findViewById(R.id.folderRows);
                TextView row = (TextView) rows.getChildAt(index);
                displayed.set(row.getText().toString());
            });
            if (expected.get().equals(displayed.get())) return;
            SystemClock.sleep(20);
        } while (SystemClock.elapsedRealtime() < deadline);
        assertEquals(expected.get(), displayed.get());
    }
}
