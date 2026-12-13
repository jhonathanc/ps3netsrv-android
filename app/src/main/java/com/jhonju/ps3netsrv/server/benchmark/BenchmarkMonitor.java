package com.jhonju.ps3netsrv.server.benchmark;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Records the payload accepted by NETISO socket writes, per benchmark mount connection. */
public final class BenchmarkMonitor {
  private static final BenchmarkMonitor INSTANCE = new BenchmarkMonitor();
  private static final long SECOND_NS = TimeUnit.SECONDS.toNanos(1);
  private static final int MAX_SAMPLES = 180;
  private static final int MAX_COMPLETED = 20;

  private final Map<Long, Session> active = new HashMap<>();
  private final ArrayDeque<Snapshot> completed = new ArrayDeque<>();
  private long nextId;

  public static BenchmarkMonitor getInstance() {
    return INSTANCE;
  }

  public synchronized Session open(String clientAddress) {
    Session session = new Session(++nextId, clientAddress);
    active.put(session.id, session);
    return session;
  }

  public void close(Session session) {
    Snapshot snapshot = session.snapshot(System.nanoTime(), false);
    synchronized (this) {
      if (active.remove(session.id) == null) return;
      if (completed.size() == MAX_COMPLETED) completed.removeLast();
      completed.addFirst(snapshot);
    }
  }

  public synchronized List<Snapshot> snapshots() {
    long now = System.nanoTime();
    List<Snapshot> snapshots = new ArrayList<>(active.size() + completed.size());
    for (Session session : active.values()) snapshots.add(session.snapshot(now, true));
    snapshots.addAll(completed);
    snapshots.sort(Comparator.comparingLong((Snapshot snapshot) -> snapshot.id).reversed());
    return snapshots;
  }

  public static final class Session {
    private final long id;
    private final String clientAddress;
    private final double[] samples = new double[MAX_SAMPLES];
    private int nextSample;
    private int sampleCount;
    private long mountBytes;
    private long syntheticBytes;
    private long firstStarted;
    private long lastCompleted;
    private long bucketIndex;
    private long bucketBytes;
    private double min = Double.POSITIVE_INFINITY;
    private double max;

    private Session(long id, String clientAddress) {
      this.id = id;
      this.clientAddress = clientAddress;
    }

    /** Called only after a successful socket write of ISO bytes. */
    public synchronized void record(long started, long completed, int written, int synthetic) {
      mountBytes += written - synthetic;
      if (synthetic == 0) return;
      if (syntheticBytes == 0) firstStarted = started;
      lastCompleted = completed;
      long index = (completed - firstStarted) / SECOND_NS;
      if (index > bucketIndex) {
        addSample(bucketBytes * 0.000008);
        long emptyBuckets = index - bucketIndex - 1;
        for (long i = 0; i < Math.min(emptyBuckets, MAX_SAMPLES); i++) addSample(0);
        bucketIndex = index;
        bucketBytes = 0;
      }
      bucketBytes += synthetic;
      syntheticBytes += synthetic;
    }

    private void addSample(double speed) {
      samples[nextSample] = speed;
      nextSample = (nextSample + 1) % MAX_SAMPLES;
      sampleCount = Math.min(sampleCount + 1, MAX_SAMPLES);
      min = Math.min(min, speed);
      max = Math.max(max, speed);
    }

    synchronized Snapshot snapshot(long now, boolean active) {
      long elapsedNanos = lastCompleted - firstStarted;
      double average = elapsedNanos > 0 ? syntheticBytes * 8000.0 / elapsedNanos : 0;
      // Until the first full bin, report the bytes so far in a full second.
      double lastBucket = sampleCount > 0
          ? samples[(nextSample + MAX_SAMPLES - 1) % MAX_SAMPLES] : bucketBytes * 0.000008;
      double current = active && syntheticBytes > 0 && now - lastCompleted < SECOND_NS ? lastBucket : 0;
      List<Double> history = new ArrayList<>(sampleCount);
      for (int i = 0; i < sampleCount; i++) {
        history.add(samples[(nextSample - sampleCount + i + MAX_SAMPLES) % MAX_SAMPLES]);
      }
      double minimum = sampleCount == 0 ? average : min;
      double maximum = sampleCount == 0 ? average : max;
      return new Snapshot(id, clientAddress, active, mountBytes, syntheticBytes,
          (double) elapsedNanos / SECOND_NS, current, average, minimum, maximum, history);
    }
  }

  public static final class Snapshot {
    public final long id;
    public final String clientAddress;
    public final boolean active;
    public final long mountBytes;
    public final long syntheticBytes;
    public final double elapsedSeconds;
    public final double instantaneousMbps;
    public final double averageMbps;
    public final double minMbps;
    public final double maxMbps;
    public final List<Double> samplesMbps;

    private Snapshot(long id, String clientAddress, boolean active, long mountBytes, long syntheticBytes,
        double elapsedSeconds, double instantaneousMbps, double averageMbps, double minMbps, double maxMbps,
        List<Double> samplesMbps) {
      this.id = id;
      this.clientAddress = clientAddress;
      this.active = active;
      this.mountBytes = mountBytes;
      this.syntheticBytes = syntheticBytes;
      this.elapsedSeconds = elapsedSeconds;
      this.instantaneousMbps = instantaneousMbps;
      this.averageMbps = averageMbps;
      this.minMbps = minMbps;
      this.maxMbps = maxMbps;
      this.samplesMbps = Collections.unmodifiableList(samplesMbps);
    }
  }
}
