package com.jhonju.ps3netsrv.app;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.snackbar.Snackbar;
import com.jhonju.ps3netsrv.R;
import com.jhonju.ps3netsrv.app.utils.NetworkUtils;
import com.jhonju.ps3netsrv.server.utils.FileLogger;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.content.pm.PackageManager.PERMISSION_GRANTED;

public class FirstFragment extends Fragment {
  private static final long ADDRESS_REFRESH_MS = 2000;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable refreshAddresses = this::checkAddresses;
  private ExecutorService addressExecutor;
  private boolean checkingAddresses;
  private boolean startRequested;
  private Set<InetAddress> localAddresses = Collections.emptySet();
  private TextView serverStatus;
  private Button startStop;

  private final ActivityResultLauncher<String> notificationPermission =
      registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> startServer());

  @Override
  public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
    return inflater.inflate(R.layout.fragment_first, container, false);
  }

  @Override
  public void onViewCreated(@NonNull View view, Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    serverStatus = view.findViewById(R.id.tvServerStopped);
    startStop = view.findViewById(R.id.button_start_stop_server);
    PS3NetService.getState().observe(getViewLifecycleOwner(), state -> {
      updateStartStop(state);
      startStop.setText(state.isActive() ? R.string.stop_server : R.string.start_server);
      switch (state.status) {
        case RUNNING:
          showRunningState(state);
          checkAddresses();
          break;
        case STARTING:
          serverStatus.setText(R.string.server_starting);
          break;
        case STOPPING:
          serverStatus.setText(R.string.server_stopping);
          break;
        default:
          serverStatus.setText(R.string.server_stopped);
      }
    });
    startStop.setOnClickListener(button -> {
      ServerState state = PS3NetService.getState().getValue();
      try {
        if (state.status == ServerState.Status.RUNNING) {
          PS3NetService.stop(requireContext());
        } else if (state.status == ServerState.Status.STOPPED && addressExecutor != null) {
          startRequested = true;
          updateStartStop(state);
          checkAddresses();
        }
      } catch (RuntimeException e) {
        showError(state.status == ServerState.Status.RUNNING
            ? R.string.error_stop_server : R.string.error_start_server, e);
      }
    });
    view.findViewById(R.id.button_allow_background).setOnClickListener(button -> {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
      try {
        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:" + requireContext().getPackageName())));
      } catch (ActivityNotFoundException | SecurityException e) {
        try {
          startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (ActivityNotFoundException | SecurityException fallbackError) {
          showError(R.string.error_open_battery_settings, fallbackError);
        }
      }
    });
    updateBatteryControls();
  }

  private void checkAddresses() {
    ExecutorService executor = addressExecutor;
    ServerState state = PS3NetService.getState().getValue();
    if (executor == null || checkingAddresses
        || (!startRequested && state.status != ServerState.Status.RUNNING)) return;

    Context app = requireContext().getApplicationContext();
    checkingAddresses = true;
    executor.execute(() -> {
      try {
        Set<InetAddress> addresses = NetworkUtils.getLocalAddresses(app);
        handler.post(() -> onAddressesChecked(executor, addresses, null));
      } catch (RuntimeException e) {
        handler.post(() -> onAddressesChecked(executor, null, e));
      }
    });
  }

  private void onAddressesChecked(ExecutorService executor, Set<InetAddress> addresses, RuntimeException error) {
    if (executor != addressExecutor) return;

    checkingAddresses = false;
    boolean shouldStart = startRequested;
    startRequested = false;
    ServerState state = PS3NetService.getState().getValue();
    updateStartStop(state);
    if (error == null) localAddresses = addresses;
    if (state.status == ServerState.Status.RUNNING) {
      if (error != null) FileLogger.logWarning(getString(R.string.error_refresh_server_address), error);
      showRunningState(state);
      handler.removeCallbacks(refreshAddresses);
      handler.postDelayed(refreshAddresses, ADDRESS_REFRESH_MS);
    } else if (shouldStart && state.status == ServerState.Status.STOPPED) {
      try {
        if (error != null) {
          showError(R.string.error_refresh_server_address, error);
        } else if (localAddresses.isEmpty()) {
          Snackbar.make(startStop, R.string.connection_disabled, Snackbar.LENGTH_LONG).show();
        } else if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.POST_NOTIFICATIONS) != PERMISSION_GRANTED) {
          notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
        } else {
          startServer();
        }
      } catch (RuntimeException e) {
        showError(R.string.error_start_server, e);
      }
    }
  }

  private void updateStartStop(ServerState state) {
    startStop.setEnabled(!startRequested
        && (state.status == ServerState.Status.STOPPED || state.status == ServerState.Status.RUNNING));
  }

  private void showRunningState(ServerState state) {
    Set<String> ipv4 = new TreeSet<>();
    Set<String> ipv6 = new TreeSet<>();
    for (InetAddress address : localAddresses) {
      (address instanceof Inet4Address ? ipv4 : ipv6).add(address.getHostAddress());
    }
    Set<String> addresses = ipv4.isEmpty() ? ipv6 : ipv4;
    Set<String> folders = new LinkedHashSet<>();
    for (String folder : state.folders) {
      folders.add(folder.startsWith("content:") ? Uri.decode(folder) : folder);
    }
    String address = addresses.isEmpty() ? "—" : TextUtils.join(", ", addresses);
    String status = getString(R.string.server_running, address, state.port, TextUtils.join("\n", folders));
    if (!TextUtils.equals(serverStatus.getText(), status)) serverStatus.setText(status);
  }

  private void startServer() {
    if (!isAdded()) return;
    try {
      // Notification denial does not prevent a foreground service from running.
      PS3NetService.startOnLan(requireContext());
    } catch (RuntimeException e) {
      showError(R.string.error_start_server, e);
    }
  }

  private void showError(@StringRes int messageId, RuntimeException error) {
    View view = getView();
    if (view != null) {
      String message = getString(messageId);
      FileLogger.logError(message, error);
      Snackbar.make(view, message, Snackbar.LENGTH_LONG).show();
    }
  }

  @Override
  public void onStart() {
    super.onStart();
    addressExecutor = Executors.newSingleThreadExecutor();
    updateStartStop(PS3NetService.getState().getValue());
    checkAddresses();
  }

  @Override
  public void onStop() {
    handler.removeCallbacks(refreshAddresses);
    addressExecutor.shutdownNow();
    addressExecutor = null;
    checkingAddresses = false;
    startRequested = false;
    super.onStop();
  }

  @Override
  public void onDestroyView() {
    serverStatus = null;
    startStop = null;
    super.onDestroyView();
  }

  @Override
  public void onResume() {
    super.onResume();
    updateBatteryControls();
  }

  private void updateBatteryControls() {
    View view = getView();
    if (view == null) return;
    boolean needsExemption = false;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      PowerManager pm = (PowerManager) requireContext().getSystemService(Context.POWER_SERVICE);
      needsExemption = pm != null && !pm.isIgnoringBatteryOptimizations(requireContext().getPackageName());
    }
    view.findViewById(R.id.battery_optimization_notice)
        .setVisibility(needsExemption ? View.VISIBLE : View.GONE);
  }
}
