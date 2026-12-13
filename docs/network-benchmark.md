# PS3NetSrv Network Benchmark

## Running a benchmark

1. Open **Network Benchmark** from the Android app's menu and enable the benchmark disc. Start the server from the main screen if needed.
2. Point webMAN MOD at the Android server and refresh its network game list. Find **PS3NetSrv Network Benchmark** under PS3 games. Mount it and launch the disc from the PS3's XMB.
3. Select the mode and duration with the DualShock 3, then press **Cross** to start. The app shows controls for stopping, changing the mode and duration, viewing results, and exiting.
4. Open **Network Benchmark** on Android to follow the mount. Select a connection to review or share its statistics as text. The app retains the 20 most recent closed mounts in memory while the Android process is alive.

The disc is exposed as `/PS3ISO/PS3NetSrv Network Benchmark.iso`, including on a server with no shared folders. A physical file at the same path takes priority. Disabling the feature removes the virtual entry from new lookups. A currently open mount can finish reading until the client disconnects or the server stops.

The console needs a NETISO client that can mount PS3 games and firmware that can execute PSL1GHT homebrew from a mounted disc. ProDG can load the debug build separately. A ProDG debug launch alone cannot supply `/dev_bdvd` or exercise the NETISO mount path.

## What the measurements mean

- **ISO read rate** measures bytes returned by reads of `/dev_bdvd/PS3_GAME/USRDIR/DATA/` with a monotonic clock. For a NETISO mount, webMAN MOD sets the server address and port when it mounts the ISO. The homebrew's latency includes the filesystem, and its block size is the size requested from the filesystem. [webMAN MOD mount code](https://github.com/aldostools/webMAN-MOD/blob/master/include/mount/mount_net.h)
- **Android** measures payload bytes after successful NETISO socket writes. It tracks mount and executable reads separately from synthetic payload bytes. The synthetic sample window covers the first through last successful payload writes on each mounted connection. This can include the homebrew's warm-up, repeated runs, and idle periods followed by further reads. A successful socket write reports bytes accepted for sending. TCP buffering, retransmissions, and link-layer overhead can make interface traffic differ from both totals.
- **Caching and read-ahead** can affect the ISO read rate. Cobra 8.5 for PEX 4.93 can satisfy a repeated 2,048-byte sector read in its disc proxy before it reaches the NETISO client. The LV2 read calls do not report the origin of the returned bytes. The application uses a working set of 24 GiB and a reproducible distribution of offsets. Sequential reads progress through the payload before wrapping. Compare the PS3 and Android totals over the same part of one run to detect discrepancies. The protocol does not carry a homebrew run ID or timestamps, so the app cannot pair runs or reconcile their clocks automatically. [Cobra disc proxy](https://github.com/xXEvilnatXx/Cobra-PS3/blob/main/8.5/4.93/EVILNAT/PEX/SRC/stage2/storage_ext.c#L795-L822)
- **Blu-ray** is the nominal sequential BD-ROM reference. Sony specifies a 2× PS3 drive, and 1× is 36 Mbps. The benchmark uses 72 Mbps or 9 MB/s, decimal units, and computes the equivalent Blu-ray speed by dividing the average Mbps by 36. Consider time below the reference, latency, and errors when evaluating stability. [Sony Interactive Entertainment PS3 specifications](https://sonyinteractive.com/en/press-releases/2007/sony-computer-entertainment-europe-announces-hardware-specification-of-playstation3-for-europe/), [Sony Blu-ray Disc format announcement](https://www.sony.com/en/SonyInfo/News/Press/200202/02-0219E/)

## Implementation and build

Android reuses `VirtualIsoFile` to generate the PS3 disc headers, ISO 9660 tree and Joliet descriptors. A synthetic `IFile` tree supplies the resources and eight 3 GiB data files. One immutable 4 MiB pseudo-random pattern is initialized on the first payload read and copied into the existing connection buffer. The ISO uses 64-bit byte offsets and occupies no disk space beyond its small packaged resources. NETISO uses its existing directory, stat and read commands. No auxiliary protocol is required.

A regular Android build uses the PSL1GHT payload under `ps3-benchmark/bundle`. Gradle validates and stages `PS3_DISC.SFB`, `PARAM.SFO`, `ICON0.PNG`, `EBOOT.BIN`, and the notices for the embedded glyphs. The virtual ISO includes those notices in its `LICENSES` directory. For a clean rebuild of the console application, use the [homebrew build instructions](../ps3-benchmark/README.md). From the repository root:

```sh
make -C ps3-benchmark disc-2020
./gradlew :app:assembleDebug -Pps3BenchmarkDiscDir=ps3-benchmark/build/psl1ght-2020/disc
```

On Windows, run `make` inside WSL and use `gradlew.bat` with the same Gradle property. To update the bundled payload after a homebrew change, copy the four generated files with their directory structure from `ps3-benchmark/build/psl1ght-2020/disc` to `ps3-benchmark/bundle` after running the native tests.

## Validation commands

```sh
python3 tests/jvm/run.py
make -C ps3-benchmark test
./gradlew :app:testDebugUnitTest :app:lintDebug :app:connectedDebugAndroidTest
```

With a server running and the feature enabled, the live test parses the disc over NETISO, verifies the bundled files and checks both kinds of byte reads. Add `--seconds 30` to measure throughput from the test client. The throughput is specific to that client and network path.

```sh
python3 -m pip install --target build/netiso-test pycdlib
PYTHONPATH=build/netiso-test python3 tests/netiso/inspect_benchmark.py ANDROID_IP \
  --bundle ps3-benchmark/bundle --seconds 30
```

Disable the disc and run the same script with `--expect-hidden` to verify enumeration and open immediately reflect the setting. For a loopback test without Android, serve `ps3-benchmark/bundle` with `python3 tests/jvm/run.py --serve-benchmark ps3-benchmark/bundle` and use `127.0.0.1` as the address.

## Hardware verification

- Android 16 / API 36 ran the physical-device UI checks for persistence and separate synthetic/disc counters. A LAN client parsed the ISO 9660 and Joliet descriptors and matched the four packaged files. The reported ISO size was about 25.77 GB, including the eight 3 GiB files.
- On the PEX 4.93 test console with Cobra 8.5 and webMAN MOD 1.47.50g, webMAN enumerated and mounted the disc with its XMB mount action. The server received `STAT_FILE`, `OPEN_FILE`, and critical read requests from the PS3. Files read through `/dev_bdvd` matched the original executable and metadata. Starting the original executable then caused the console to restart into disk verification.
- The updated executable supplies explicit PPU process parameters and uses the PSL1GHT startup/runtime from November 2020. It passed native tests, PC NETISO validation, and RSX initialization in RPCS3 headless mode. The original executable also initialized in RPCS3.
- On the same physical PEX 4.93 console in Debug mode, the PC JVM server served the updated virtual ISO over NETISO. ProDG Target Manager loaded the mounted `/dev_bdvd/PS3_GAME/USRDIR/EBOOT.BIN` with **Load from device** enabled and **Reset target** unselected. The homebrew completed a 30.028 s sequential run without a restart. It reported 1,081,081,856 bytes, 1,031 operations, zero read errors, zero seconds below reference, 288.02 Mbps average, 285.21 Mbps minimum, 293.60 Mbps maximum, and P95/P99 read latencies of 31.74/32.77 ms. The PC accepted 1,189,085,184 bytes of synthetic payload for socket transmission at 287.90 Mbps over 33.041 s, including the three-second warm-up. Direct XMB boot of this revision, other firmware, and HEN configurations require their own validation.
- An earlier build reported completed framebuffer flips while the physical HDMI display stayed black. The next build initialized the display buffers with the RSX, transferred rendered pixels through RSX DMA, and continued alternating the buffers while idle. The dashboard was confirmed visible on the TV at 720p. The build with controller labels was then loaded from the mounted ISO through ProDG in Debug mode without launch arguments. The console reported 1920×1080 progressive HDMI output, the sampled framebuffer pixels matched, and the dashboard and labels were confirmed visible on the TV.
- The packaged disc resources occupy about 337 KiB, including all 20 translations and their glyphs. The 4 MiB JVM pattern is shared across connections. Each connection reuses the server's existing at-most-4 MiB transfer buffer and has a small ISO metadata map and sample history.
