package com.jhonju.ps3netsrv.server.benchmark;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class BenchmarkMonitorRegressionTest {
  private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
  private static final int MB = 1_000_000;

  public static void main(String[] args) {
    BenchmarkMonitor monitor = new BenchmarkMonitor();
    BenchmarkMonitor.Session session = monitor.open("test PS3");
    session.record(0, 1, 512, 0);
    BenchmarkMonitor.Snapshot snapshot = session.snapshot(SECOND, true);
    check(snapshot.mountBytes == 512 && snapshot.syntheticBytes == 0 && snapshot.elapsedSeconds == 0
        && snapshot.samplesMbps.isEmpty(), "metadata does not start throughput sampling");

    session.record(SECOND, SECOND + 5, MB + 100, MB);
    snapshot = session.snapshot(SECOND + 5, true);
    check(snapshot.instantaneousMbps == 8 && snapshot.samplesMbps.isEmpty(),
        "the initial partial second does not create a chart spike");
    session.record(SECOND + 5, 2 * SECOND + 5, MB, MB);
    session.record(2 * SECOND + 5, 4 * SECOND + 10, 2 * MB, 2 * MB);
    snapshot = session.snapshot(4 * SECOND + 10, true);
    check(snapshot.mountBytes == 612 && snapshot.syntheticBytes == 4L * MB
        && Math.abs(snapshot.averageMbps - (32.0 / 3)) < 1e-6,
        "average uses counted bytes over the full observed duration, including pauses");
    check(snapshot.samplesMbps.equals(Arrays.asList(8.0, 8.0, 0.0))
        && snapshot.minMbps == 0 && snapshot.maxMbps == 8,
        "full one-second samples keep internal gaps and exclude the final partial second");
    snapshot = session.snapshot(5 * SECOND + 10, true);
    check(snapshot.active && snapshot.instantaneousMbps == 0 && snapshot.samplesMbps.size() == 3,
        "idle mount stays open while throughput reaches zero and the chart stops advancing");

    session.record(5 * SECOND, 100_000 * SECOND, MB, MB);
    snapshot = session.snapshot(100_000 * SECOND, false);
    check(snapshot.samplesMbps.size() == 180 && snapshot.samplesMbps.get(179) == 0,
        "long pauses preserve a bounded chart");
    monitor.close(session);
    for (int i = 0; i < 25; i++) monitor.close(monitor.open("reopened PS3"));
    List<BenchmarkMonitor.Snapshot> history = monitor.snapshots();
    check(history.size() == 20 && !history.get(0).active && history.get(0).id > history.get(19).id,
        "closed mount history is bounded and newest first");
  }

  private static void check(boolean ok, String description) {
    if (!ok) throw new AssertionError(description);
    System.out.println("PASS " + description);
  }
}
