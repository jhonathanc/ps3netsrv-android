package com.jhonju.ps3netsrv.app;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import android.view.Menu;
import android.view.MenuItem;

import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.app.utils.LocaleHelper;

public class MainActivity extends AppCompatActivity {
    private static final String STATE_WITH_SERVER_FRAGMENT = "state_with_server_fragment";

    private String currentLanguage;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.onAttach(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // A saved state from an older APK can reference the removed NavHostFragment.
        if (savedInstanceState != null && !savedInstanceState.getBoolean(STATE_WITH_SERVER_FRAGMENT)) {
            savedInstanceState = null;
        }
        super.onCreate(savedInstanceState);
        PS3NetService.configureDiagnostics(this);
        currentLanguage = LocaleHelper.getLanguage(this);
        setContentView(R.layout.activity_main);
        // setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_WITH_SERVER_FRAGMENT, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        String storedLanguage = LocaleHelper.getLanguage(this);
        if (!currentLanguage.equals(storedLanguage)) {
            recreate();
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_main, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_benchmark) {
            startActivity(new Intent(this, BenchmarkActivity.class));
            return true;
        } else if (id == R.id.action_settings) {
            Intent intent = new Intent(this, SettingsActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
            return true;
        } else if (id == R.id.action_about) {
            Intent intent = new Intent(this, AboutActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
