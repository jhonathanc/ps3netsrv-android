package com.jhonju.ps3netsrv.app;

/** Confirms LAN loss across consecutive successful observations. */
final class LanLossDetector {
  private boolean lanWasAvailable;
  private boolean missedLastObservation;

  LanLossDetector(boolean lanWasAvailable) {
    this.lanWasAvailable = lanWasAvailable;
  }

  boolean observe(boolean lanAvailable) {
    if (lanAvailable) {
      lanWasAvailable = true;
      missedLastObservation = false;
      return false;
    }
    if (!lanWasAvailable) return false;
    boolean confirmed = missedLastObservation;
    missedLastObservation = true;
    return confirmed;
  }

  void skipObservation() {
    missedLastObservation = false;
  }
}
