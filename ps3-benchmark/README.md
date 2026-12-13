# PS3NetSrv Network Benchmark for PS3

The homebrew opens the eight synthetic files under `/dev_bdvd/PS3_GAME/USRDIR/DATA` and reads them through the mounted disc path. For a NETISO mount, webMAN MOD passes the IP and port of the selected server to the disc client. The Android server builds the ISO with the executable, disc metadata, and these logical file extents. The 24 GiB of synthetic files are generated on demand from memory on Android. [webMAN MOD mount code](https://github.com/aldostools/webMAN-MOD/blob/master/include/mount/mount_net.h)

## Run on PS3

Enable **Network Benchmark** in the Android app and start the NETISO server. Configure webMAN MOD to use that server, mount **PS3NetSrv Network Benchmark** from its PS3 ISO list, then start the disc from the **Game** column. This flow requires firmware and a mount client that support booting homebrew from a NETISO disc.

The homebrew reads the PS3's **System Language** at startup and supports all 20 languages in that setting. It uses English (United States) if the language query fails or returns an unknown value. [PlayStation 3 system languages](https://manuals.playstation.net/document/en/ps3/current/settings/systemlanguage.html)

| Input | Action |
| --- | --- |
| Cross | Start or stop |
| Square | Cycle the mode while idle |
| D-pad left or right | Cycle 30 s, 1 min, 5 min, 15 min, 30 min, 60 min, or unlimited |
| Triangle | Switch between the live graph and the results |
| R1 | Restart with the current mode and duration |
| Circle | Exit to the XMB |

The default test is sequential for 60 seconds. Measurement starts after a three-second warm-up. Opening errors appear in the status and log. The results report short reads and seek/read errors, with warm-up errors accounted for on their own. The worker aborts after three consecutive errors. Stop and restart take effect after the current disc operation finishes.

The footer shows controller symbols and labels for their actions. It dims Square and the directional buttons during a run, when mode and duration are locked. Cross changes between Start and Stop. Triangle changes between Results and Dashboard.

| Mode | Disc access |
| --- | --- |
| Sequential | Sequential 1 MiB reads |
| Random | Reproducible order of 64 KiB reads through the disc |
| Mixed | Seven sequential then one pseudo-random 256 KiB read, from disjoint regions |
| Block size | 4, 16, 64, and 256 KiB, then 1 and 4 MiB. Finite runs divide the set duration by six. Unlimited runs rotate sizes every ten seconds. |
| Latency | Reproducible order of 4 KiB reads |
| Blu-ray simulation | Paced 256 KiB reads, draining a 2 MiB simulated playback buffer at 9 MB/s |
| Stability | Sequential 1 MiB reads for the selected duration |

## Measurement

- The console counts bytes returned to the homebrew by LV2. Its average uses all measured bytes and elapsed time from the monotonic PPU timebase. Latency covers positioning when needed and the read itself, including failed attempts. P95 and P99 estimate the specified quantiles with the upper edge of each histogram bucket, bounded by the measured maximum.
- The one-second graph shows the last 90 sample windows. Data counts at read completion. An ongoing stall shows zero instantaneous speed after one second without a report, and completed intervals during that stall are included once the read returns. A terminal partial window contributes to elapsed time below reference. Up to the first second of a short interrupted run also supplies its only speed sample.
- The nominal sequential reference is 72 Mbps or 9 MB/s. Sony specifies a 2× BD-ROM drive and the Blu-ray Disc Association specifies 36 Mbps at 1×. Consider latency, stalls, and the time below reference along with the average. [PS3 specifications](https://www.playstation.com/content/dam/global_pdc/en/corporate/support/manuals/ps3-docs/MEA_EN_PS3%20CECH-4304C%20SS_Web.pdf#page=12) · [Blu-ray Disc Format white paper](https://educypedia.karadimov.info/library/general_bluraydiscformat-15263.pdf#page=26)
- Sequential tests advance to fresh extents for warm-up and measurement and rotate the starting extent between runs in the same application session. Random and latency modes visit each aligned address once per pass, with 1 GiB dedicated to warm-up. The mixed mode also uses the warm-up region and reads its sequential and random blocks in different halves. Long sessions can wrap. Repeating random tests deliberately revisits the same address order for comparisons.
- The webMAN MOD NETISO source uses `NETISO_CMD_READ_FILE_CRITICAL` for ordinary ISO reads. Its explicit sector cache applies to the raw 2352-byte CD path. The homebrew measures at the LV2 file API, which does not report whether a read was served from a buffer or cache before reaching that client. [webMAN MOD NETISO source](https://github.com/aldostools/webMAN-MOD/blob/master/_Projects_/netiso/main.c)
- Compare overlapping measurement periods on both devices. Android counts payload bytes accepted by the server socket, so read-ahead, cache, socket buffers, warm-up, and different start times can create differences. For example, the Android payload counter includes the PS3's warm-up while the PS3 main results start three seconds later. Packet-level Ethernet or Wi-Fi throughput requires independent interface instrumentation.
- The 4 MiB read buffer is reused across operations. Rendering and controls run on the main thread, with disc I/O on a worker. The CPU draws into a canvas in mapped main memory. The RSX transfers changed pixels to two display buffers and keeps presenting them while the UI is idle. The canvas allocation and the two RSX buffers use 4 MiB and about 7.03 MiB at 720p, or 8 MiB and about 15.82 MiB at 1080p. The command buffer has its own 1 MiB allocation.

## Build and test

Use [PSL1GHT](https://github.com/ps3dev/PSL1GHT) with the [PS3 toolchain](https://github.com/ps3dev/ps3toolchain). On Debian or Ubuntu, the asset generators use Python 3, Pillow 9.1+, `python3-fonttools`, `fonts-dejavu-core`, and `fonts-noto-cjk`. Set `FONT_CJK` and `FONT_CJK_BOLD` to the Noto Sans CJK Regular and Bold TTC files if they are installed outside the default directory. The bundled executable uses the 2020 startup objects and `librt` from PSL1GHT `6e565a7`.

The translation catalogue is in [`tools/ui_translations.json`](tools/ui_translations.json). The build checks message coverage, format specifiers and glyph coverage, then embeds the translations and rasterized glyphs in the EBOOT. Japanese, Korean, Simplified Chinese and Traditional Chinese use their own regional Noto Sans CJK faces.

```sh
PS3DEV=/usr/local/ps3dev PSL1GHT=/usr/local/ps3dev make -C ps3-benchmark disc-2020
make -C ps3-benchmark test
```

`disc-2020` verifies the SHA-256 of the pinned source archive and builds the CRT objects, linker script, and `librt` in an isolated directory. The resulting disc files are in `ps3-benchmark/build/psl1ght-2020/disc`. For a comparison with the installed runtime, `make -C ps3-benchmark disc debug` writes its disc files to `ps3-benchmark/build/disc`. Both builds check for valid PPU process parameters before wrapping the ELF as a SELF.

The Android build packages `ps3-benchmark/bundle` by default. Pass `-Pps3BenchmarkDiscDir=ps3-benchmark/build/psl1ght-2020/disc` to Gradle to use a fresh 2020 build. Gradle includes the font notices in both cases. Android supplies the synthetic extents at runtime.

The `debug` builds include `benchmark.elf` and `benchmark.fake.self` in the same build directory as `disc/`. Where the launcher supports arguments, pass `--autorun` to run the 30-second sequential test against an already mounted disc and log its counters to the PS3's TTY. The normal disc boot prefers 1080p when available, uses the console's current resolution as a fallback, and waits for controller input. Pass `--720p` to request 720p for a video test. Native tests run on a Linux host with a C11 compiler and pthreads and include read planning, sample and latency calculations, simulated playback, and error, interruption, and restart behavior against a test LV2 backend.

## Licenses

Original code, the procedural icon and disc metadata follow the [project license](../LICENSE.TXT). The disc executable statically uses [PSL1GHT under MIT](licenses/PSL1GHT.txt), [newlib's collected licenses](licenses/Newlib.txt), and compiler runtime under the [GCC Runtime Library Exception](https://www.gnu.org/licenses/gcc-exception-3.1.html).

The EBOOT contains rasterized glyphs and metrics from DejaVu Sans and Noto Sans CJK. Both licenses permit commercial distribution with the application and retain their own terms for the glyph data. The APK carries the notices under `assets/benchmark/LICENSES/`, and the disc carries them under `/LICENSES/`. [DejaVu Sans notice](bundle/LICENSES/DEJAVU.TXT) · [Noto Sans CJK notice](bundle/LICENSES/NOTOCJK.TXT)

Pillow and fontTools run on the build host. [Pillow licence](https://github.com/python-pillow/Pillow/blob/main/LICENSE) · [fontTools licence](https://github.com/fonttools/fonttools/blob/main/LICENSE)
