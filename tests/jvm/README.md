# Server regression tests

Run from the repository root with Python 3 and JDK 11 or newer:

```sh
python3 tests/jvm/run.py
```

Set `JAVA_HOME` when the JDK is not on PATH. The runner uses the cached
`org.json:json:20180813` jar or downloads it from Maven Central. For offline use,
pass `--json-jar /path/to/json-20180813.jar`. Outputs go under `build/jvm-regression`.

The suite compiles the actual server commands, socket workers, filesystem and
SAF adapters, virtual ISO implementation, and settings service with Java 8
language/API checks. Android services, the document provider, preferences, and
logging use small test doubles. Production sources are not transformed.

Coverage includes truncated frames/writes, normal and critical reads, streaming
above 4 MiB, real TCP disconnects, resource ownership, UTF-8 directory records,
root priority and traversal, multipart ISO reads, virtual ISO payloads, aligned
Redump decryption, settings migration, IP filters, and concurrent admission
(100 rounds of 32 clients with limit 1, plus unlimited and limit 3).

Real TCP sessions check the shared receive deadline for partial headers, paths,
and uploads, as well as connection cleanup after unsupported commands. A separate
test leaves a disc mounted beyond the same shortened request deadline and then
verifies exact critical-read bytes. Mounted connections can remain idle between
commands and close when the server stops.

Virtual directory mounts exercise the actual OPEN_FILE and critical-read commands
with `/***DVD***/PKG` and `/***PS3***/GAMES/...`, including SAF roots, ISO 9660
and Joliet descriptors, package payloads, explicit DVD/PS3 selection, trailing NUL
paths and failure replies for invalid sources. Plain GAMES paths retain automatic
detection. Joliet checks cover Unicode names, path tables, unique aliases for
long names and metadata reuse from the SAF scan.

CHD coverage exercises decoded NETISO sizes and reads, CD sector extraction, CUE
generation, shared-root priority for CUE files, and error responses for unsupported
codecs and corrupt maps. The Android
`ChdCompatibilityTest` compares decoded images against hashes of the original
synthetic discs for every supported codec.

These tests do not replace an Android APK build, Android lint, or device testing.
Changing the stub SDK level exercises guarded branches, not the Android runtime.
The fake SAF provider does not model permission revocation or all provider quirks.
The symlink integration test is skipped when the host disallows symlink creation;
it also runs in Linux CI. Validate the APK on API 14, API 21–25, and a recent API,
including network/lifecycle changes and mounting games through a real PS3 client.

Modernization coverage also checks exact protocol serialization, SFO handle
ownership on valid/invalid inputs, SAF descriptor cleanup, recursive directory
sizes across multiple roots, and trailing NUL path normalization.
The Android `DesugaringCompatibilityTest` exercises the packaged collection
backports, default interface methods and automatic resource cleanup; see
[Android compatibility](../../docs/android-compatibility.md) for device checks.

Server lifecycle regressions include cancellation before the listener starts,
occupied-port failure, closing idle accepted clients on stop, immediate port reuse
and 100 immediate start/stop races. See [service/device validation](../../docs/server-lifecycle.md)
for screen recreation, background execution and Doze checks.

Benchmark tests traverse the generated ISO metadata, compare deterministic reads
across extent and buffer boundaries, issue the existing NETISO read commands on two
real localhost connections, and verify enablement, socket accounting and sample
math. Their tiny PS3 asset fixtures exist only to test the Java layout.

To validate the actual PS3 assets on a computer with no Android device, build the
homebrew and serve its disc tree through the production NETISO handlers:

```sh
python3 tests/jvm/run.py --serve-benchmark ps3-benchmark/build/disc --port 38008
```

The test host listens on the selected TCP port and offers
`/PS3ISO/PS3NetSrv Network Benchmark.iso`. Stop it with Ctrl+C.
