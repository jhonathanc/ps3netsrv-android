#include "worker.h"

#include <inttypes.h>
#include <malloc.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include <sys/file.h>
#include <sys/systime.h>
#include <sys/thread.h>

#define BLOCK_ROUND (UINT64_C(4) << 20)
#define DATA_DIRECTORY "/dev_bdvd/PS3_GAME/USRDIR/DATA"
#define PUBLISH_US 250000u
#define ERROR_SHORT_READ (-1)
#define ERROR_DISC_LAYOUT (-2)
#define ERROR_ALLOCATION (-3)

typedef struct {
    int fd;
    uint64_t position;
} DiscFile;

static uint64_t sequentialCursor;
static unsigned active, stopRequested, reportLock, reportRevision;
static unsigned testSeconds;
static BenchMode testMode;
static sys_ppu_thread_t thread;
static bool threadStarted;
static BenchReport latest;

static void publish(const BenchReport *report)
{
    while (__atomic_exchange_n(&reportLock, 1, __ATOMIC_ACQUIRE))
        sysThreadYield();
    latest = *report;
    ++reportRevision;
    __atomic_store_n(&reportLock, 0, __ATOMIC_RELEASE);
}

bool workerSnapshot(BenchReport *report, unsigned *revision)
{
    if (__atomic_exchange_n(&reportLock, 1, __ATOMIC_ACQUIRE))
        return false;
    bool changed = *revision != reportRevision;
    if (changed) {
        *report = latest;
        *revision = reportRevision;
    }
    __atomic_store_n(&reportLock, 0, __ATOMIC_RELEASE);
    return changed;
}

static int openDisc(DiscFile files[DISC_FILES])
{
    for (unsigned i = 0; i < DISC_FILES; ++i) {
        char path[96];
        snprintf(path, sizeof(path), DATA_DIRECTORY "/BENCHMARK_%02u.DAT", i);
        int error = sysLv2FsOpen(path, SYS_O_RDONLY, &files[i].fd, 0, NULL, 0);
        if (error) {
            printf("NETISO bench failed to open %s (0x%08x)\n", path, (unsigned) error);
            return error;
        }
        sysFSStat info;
        error = sysLv2FsFStat(files[i].fd, &info);
        if (error)
            return error;
        if (info.st_size != DISC_FILE_BYTES) {
            printf("NETISO bench unexpected disc size for %s (%" PRIu64 " bytes)\n",
                   path, (uint64_t) info.st_size);
            return ERROR_DISC_LAYOUT;
        }
    }
    puts("NETISO bench: opened eight /dev_bdvd benchmark files");
    fflush(stdout);
    return 0;
}

static int readDisc(DiscFile *file, const ReadRequest *request, void *buffer, uint64_t *received)
{
    if (file->position != request->offset) {
        uint64_t actual;
        int error = sysLv2FsLSeek64(file->fd, request->offset, SEEK_SET, &actual);
        if (error || actual != request->offset) {
            file->position = UINT64_MAX;
            return error ? error : ERROR_DISC_LAYOUT;
        }
    }
    int error = sysLv2FsRead(file->fd, buffer, request->bytes, received);
    file->position = error ? UINT64_MAX : request->offset + *received;
    if (*received > request->bytes)
        *received = 0;
    return error ? error : (*received < request->bytes ? ERROR_SHORT_READ : 0);
}

static void updatePlayback(BenchReport *report, const Playback *p)
{
    report->bufferedBytes = p->buffered;
    report->underrunUs = p->underrunUs;
    report->deficitBytes = p->deficit;
    report->interruptions = p->interruptions;
    report->lateReads = p->lateReads;
}

static void pace(Playback *playback, unsigned wanted)
{
    while (!__atomic_load_n(&stopRequested, __ATOMIC_RELAXED)) {
        playbackAdvance(playback, clockUs(), 0);
        unsigned delay = playbackWaitUs(playback, wanted);
        if (delay == 0)
            return;
        sysUsleep(delay > 20000u ? 20000u : delay);
    }
}

static void run(void *unused)
{
    (void) unused;
    BenchStats stats = { .report = { .state = BENCH_OPENING } };
    BenchReport *report = &stats.report;
    DiscFile files[DISC_FILES] = {0};
    for (unsigned i = 0; i < DISC_FILES; ++i)
        files[i].fd = -1;
    unsigned char *buffer = memalign(128, MAX_BLOCK_BYTES);
    int error = buffer ? openDisc(files) : ERROR_ALLOCATION;
    if (error) {
        report->state = BENCH_ERROR;
        goto done;
    }

    bool simulate = testMode == MODE_BLURAY;
    bool coldSequential = testMode != MODE_RANDOM && testMode != MODE_LATENCY && testMode != MODE_MIXED;
    ReadPlan warmup, plan;
    uint64_t warmupOffset = DISC_FILES * DISC_FILE_BYTES - RANDOM_WARMUP_BYTES;
    benchPlanInit(&warmup, simulate ? MODE_BLURAY : MODE_SEQUENTIAL,
                  coldSequential ? sequentialCursor : warmupOffset);
    uint64_t warmupStart = clockUs();
    Playback playback = { .lastUs = warmupStart, .empty = true };
    unsigned consecutiveErrors = 0;
    report->state = BENCH_WARMUP;
    publish(report);
    while (clockUs() - warmupStart < WARMUP_US &&
           !__atomic_load_n(&stopRequested, __ATOMIC_RELAXED)) {
        ReadRequest request = benchPlanNext(&warmup, 0);
        if (!coldSequential && warmup.nextSequential == 0)
            warmup.nextSequential = warmupOffset;
        if (simulate)
            pace(&playback, request.bytes);
        if (__atomic_load_n(&stopRequested, __ATOMIC_RELAXED))
            break;
        uint64_t bytes = 0;
        error = readDisc(&files[request.file], &request, buffer, &bytes);
        if (simulate)
            playbackAdvance(&playback, clockUs(), bytes);
        if (error) {
            ++report->warmupErrors;
            publish(report);
            if (++consecutiveErrors >= 3) {
                report->state = BENCH_ERROR;
                goto done;
            }
            sysUsleep(20000);
        } else {
            consecutiveErrors = 0;
        }
    }
    if (__atomic_load_n(&stopRequested, __ATOMIC_RELAXED)) {
        report->state = BENCH_STOPPED;
        goto done;
    }

    benchPlanInit(&plan, testMode, coldSequential ? warmup.nextSequential : sequentialCursor);
    uint64_t start = clockUs();
    uint64_t previous = start, published = start;
    uint64_t limit = testSeconds * SECOND_US;
    uint64_t phaseLength = testSeconds ? limit / BLOCK_COUNT : 10 * SECOND_US;
    uint64_t initialBuffer = playback.buffered;
    playback = (Playback) { .buffered = initialBuffer, .lastUs = start };
    report->state = BENCH_RUNNING;
    publish(report);
    while (!__atomic_load_n(&stopRequested, __ATOMIC_RELAXED)) {
        uint64_t now = clockUs();
        if (limit && now - start >= limit)
            break;
        unsigned phase = testMode == MODE_BLOCKS ? (unsigned) (((now - start) / phaseLength) % BLOCK_COUNT) : 0;
        ReadRequest request = benchPlanNext(&plan, phase);
        if (simulate)
            pace(&playback, request.bytes);
        if (__atomic_load_n(&stopRequested, __ATOMIC_RELAXED))
            break;
        uint64_t began = clockUs();
        if (limit && began - start >= limit)
            break;
        uint64_t bytes = 0;
        error = readDisc(&files[request.file], &request, buffer, &bytes);
        now = clockUs();
        if (simulate) {
            playbackAdvance(&playback, now, bytes);
            updatePlayback(report, &playback);
        }
        uint64_t elapsed = now - start;
        // A read completed on a boundary contributes to the closing interval.
        if (elapsed > stats.bucketElapsedUs)
            benchStatsAdvance(&stats, elapsed - 1, false);
        benchStatsRecord(&stats, bytes, now - began, now - previous, phase, request.bytes, error);
        benchStatsAdvance(&stats, elapsed, false);
        previous = now;
        if (now - published >= PUBLISH_US || error) {
            benchStatsPercentiles(&stats);
            publish(report);
            published = now;
        }
        if (error) {
            if (++consecutiveErrors >= 3) {
                report->state = BENCH_ERROR;
                break;
            }
            sysUsleep(20000);
        } else {
            consecutiveErrors = 0;
        }
    }
    uint64_t finished = clockUs();
    if (simulate) {
        playbackAdvance(&playback, finished, 0);
        updatePlayback(report, &playback);
    }
    if (report->operations)
        report->blockUs[report->phase] += finished - previous;
    benchStatsAdvance(&stats, finished - start, true);
    benchStatsPercentiles(&stats);
    if (report->state != BENCH_ERROR)
        report->state = __atomic_load_n(&stopRequested, __ATOMIC_RELAXED) ? BENCH_STOPPED : BENCH_COMPLETE;
    if (coldSequential || testMode == MODE_MIXED)
        sequentialCursor = (plan.nextSequential + 2u * BLOCK_ROUND - 1) & ~(BLOCK_ROUND - 1);

done:
    if (error)
        report->lastError = error;
    for (unsigned i = 0; i < DISC_FILES; ++i) {
        if (files[i].fd >= 0)
            sysLv2FsClose(files[i].fd);
    }
    free(buffer);
    printf("NETISO bench mode=%d state=%d us=%" PRIu64 " bytes=%" PRIu64 " ops=%" PRIu64
           " errors=%" PRIu64 " warmup_errors=%" PRIu64 " last_error=0x%08" PRIx32 "\n",
           testMode, report->state, report->elapsedUs, report->bytes, report->operations, report->errors,
           report->warmupErrors, (uint32_t) report->lastError);
    printf("NETISO bench avg_mbps=%.3f min_mbps=%.3f max_mbps=%.3f below_reference_us=%" PRIu64
           " latency_sum_us=%" PRIu64 " latency_max_us=%" PRIu64 " p95_us=%" PRIu64 " p99_us=%" PRIu64 "\n",
           benchAverageMbps(report), report->minMbps, report->maxMbps, report->belowUs, report->latencySumUs,
           report->latencyMaxUs, report->latencyP95Us, report->latencyP99Us);
    fflush(stdout);
    publish(report);
    __atomic_store_n(&active, 0, __ATOMIC_RELEASE);
    sysThreadExit(0);
}

void workerStart(BenchMode mode, unsigned seconds)
{
    if (workerActive())
        return;
    workerJoin();
    testMode = mode;
    testSeconds = seconds;
    __atomic_store_n(&stopRequested, 0, __ATOMIC_RELAXED);
    __atomic_store_n(&active, 1, __ATOMIC_RELEASE);
    BenchReport opening = { .state = BENCH_OPENING };
    publish(&opening);
    int error = sysThreadCreate(&thread, run, NULL, 1001, 128u << 10, THREAD_JOINABLE, "netiso_bench");
    if (error) {
        opening.state = BENCH_ERROR;
        opening.lastError = error;
        publish(&opening);
        __atomic_store_n(&active, 0, __ATOMIC_RELEASE);
    } else {
        threadStarted = true;
    }
}

void workerStop(void)
{
    __atomic_store_n(&stopRequested, 1, __ATOMIC_RELAXED);
}

bool workerActive(void)
{
    return __atomic_load_n(&active, __ATOMIC_ACQUIRE) != 0;
}

void workerJoin(void)
{
    if (threadStarted && !workerActive()) {
        uint64_t result;
        sysThreadJoin(thread, &result);
        threadStarted = false;
    }
}
