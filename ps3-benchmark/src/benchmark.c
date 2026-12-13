#include "benchmark.h"

#include <string.h>

#define DISC_BYTES (DISC_FILES * DISC_FILE_BYTES)
#define PLAYBACK_CACHE_BYTES (2u << 20)
#define PLAYBACK_BYTES_PER_US 9u

const unsigned blockSizes[BLOCK_COUNT] = { 4u << 10, 16u << 10, 64u << 10, 256u << 10, 1u << 20, 4u << 20 };
const unsigned durations[] = { 30, 60, 300, 900, 1800, 3600, 0 };
const unsigned durationCount = sizeof(durations) / sizeof(durations[0]);

void benchPlanInit(ReadPlan *plan, BenchMode mode, uint64_t cursor)
{
    memset(plan, 0, sizeof(*plan));
    plan->mode = mode;
    plan->nextSequential = cursor % DISC_BYTES;
}

static uint64_t randomBlock(uint64_t index, uint64_t count)
{
    // Mix in a power-of-two domain and walk the excluded slots. The bijection
    // visits each aligned address once per pass with the same order on each run.
    uint64_t mask = 1;
    while (mask < count - 1)
        mask = (mask << 1) | 1;
    uint64_t block = index % count;
    do {
        block = ((block ^ UINT64_C(0x84d6f)) * UINT64_C(0xed5ad4bb)) & mask;
        block ^= block >> 7;
        block = (block * UINT64_C(0xac4c1b51)) & mask;
        block ^= block >> 9;
    } while (block >= count);
    return block;
}

ReadRequest benchPlanNext(ReadPlan *plan, unsigned phase)
{
    unsigned size = 1u << 20;
    uint64_t offset = plan->nextSequential;
    uint64_t sequentialLimit = DISC_BYTES;
    bool random = false;
    switch (plan->mode) {
        case MODE_BLOCKS:
            size = blockSizes[phase];
            break;
        case MODE_LATENCY:
            size = 4u << 10;
            random = true;
            break;
        case MODE_RANDOM:
            size = 64u << 10;
            random = true;
            break;
        case MODE_MIXED:
            size = 256u << 10;
            sequentialLimit = DISC_BYTES / 2;
            random = plan->mixedIndex++ % 8 == 7;
            break;
        case MODE_BLURAY:
            size = 256u << 10;
            break;
        case MODE_SEQUENTIAL:
        case MODE_STABILITY:
        case MODE_COUNT:
            break;
    }
    if (random) {
        uint64_t base = plan->mode == MODE_MIXED ? sequentialLimit : 0;
        uint64_t count = (DISC_BYTES - RANDOM_WARMUP_BYTES - base) / size;
        offset = base + randomBlock(plan->randomIndex++, count) * size;
    } else {
        offset %= sequentialLimit;
    }

    ReadRequest request = { (unsigned) (offset / DISC_FILE_BYTES), offset % DISC_FILE_BYTES, size, phase };
    uint64_t remaining = DISC_FILE_BYTES - request.offset;
    if (remaining < request.bytes)
        request.bytes = remaining;
    if (!random)
        plan->nextSequential = (offset + request.bytes) % sequentialLimit;
    return request;
}

static void pushSample(BenchStats *stats, uint64_t length)
{
    BenchReport *report = &stats->report;
    double mbps = 8.0 * stats->bucketBytes / length;
    report->currentMbps = mbps;
    if (stats->samples == 0 || mbps < report->minMbps)
        report->minMbps = mbps;
    if (mbps > report->maxMbps)
        report->maxMbps = mbps;
    if (mbps < REFERENCE_MBPS)
        report->belowUs += length;
    unsigned slot = (report->historyBegin + report->historyCount) % HISTORY_SIZE;
    report->history[slot] = (float) mbps;
    if (report->historyCount < HISTORY_SIZE)
        ++report->historyCount;
    else
        report->historyBegin = (report->historyBegin + 1) % HISTORY_SIZE;
    stats->bucketElapsedUs += length;
    stats->bucketBytes = 0;
    ++stats->samples;
}

void benchStatsAdvance(BenchStats *stats, uint64_t elapsedUs, bool finish)
{
    stats->report.elapsedUs = elapsedUs;
    uint64_t interval = elapsedUs - stats->bucketElapsedUs;
    while (interval >= SECOND_US) {
        pushSample(stats, SECOND_US);
        interval -= SECOND_US;
    }
    if (finish && interval) {
        if (stats->samples == 0)
            pushSample(stats, interval);
        else if (8.0 * stats->bucketBytes / interval < REFERENCE_MBPS)
            stats->report.belowUs += interval;
    }
}

static unsigned latencyBucket(uint64_t us)
{
    if (us < 64)
        return (unsigned) us;
    unsigned exponent = 63u - __builtin_clzll(us);
    unsigned bucket = 64u + (exponent - 6u) * 16u + (unsigned) (us >> (exponent - 4u)) - 16u;
    return bucket < LATENCY_BUCKETS ? bucket : LATENCY_BUCKETS - 1;
}

static uint64_t latencyUpperBound(unsigned bucket, uint64_t maxUs)
{
    if (bucket < 64)
        return bucket;
    unsigned bin = bucket - 64;
    uint64_t upper = ((uint64_t) ((bin % 16) + 17u) << ((bin / 16) + 2u)) - 1u;
    return bucket == LATENCY_BUCKETS - 1 || upper > maxUs ? maxUs : upper;
}

void benchStatsRecord(BenchStats *stats, uint64_t bytes, uint64_t latencyUs, uint64_t phaseUs,
                      unsigned phase, unsigned requested, int32_t error)
{
    BenchReport *report = &stats->report;
    report->bytes += bytes;
    stats->bucketBytes += bytes;
    ++report->operations;
    report->errors += error != 0;
    if (error)
        report->lastError = error;
    report->latencySumUs += latencyUs;
    if (latencyUs > report->latencyMaxUs)
        report->latencyMaxUs = latencyUs;
    ++stats->latencyHistogram[latencyBucket(latencyUs)];
    report->phase = phase;
    report->requestedBytes = requested;
    report->blockBytes[phase] += bytes;
    report->blockUs[phase] += phaseUs;
}

void benchStatsPercentiles(BenchStats *stats)
{
    BenchReport *report = &stats->report;
    if (report->operations == 0)
        return;
    uint64_t rank95 = report->operations - report->operations / 20u;
    uint64_t rank99 = report->operations - report->operations / 100u;
    uint64_t seen = 0;
    bool found95 = false;
    for (unsigned i = 0; i < LATENCY_BUCKETS; ++i) {
        seen += stats->latencyHistogram[i];
        if (!found95 && seen >= rank95) {
            report->latencyP95Us = latencyUpperBound(i, report->latencyMaxUs);
            found95 = true;
        }
        if (seen >= rank99) {
            report->latencyP99Us = latencyUpperBound(i, report->latencyMaxUs);
            break;
        }
    }
}

double benchAverageMbps(const BenchReport *report)
{
    return report->elapsedUs ? 8.0 * report->bytes / report->elapsedUs : 0.0;
}

void playbackAdvance(Playback *p, uint64_t now, uint64_t completedBytes)
{
    uint64_t elapsed = now - p->lastUs;
    uint64_t consumed = elapsed * PLAYBACK_BYTES_PER_US;
    if (consumed > p->buffered) {
        p->underrunUs += elapsed - p->buffered / PLAYBACK_BYTES_PER_US;
        p->deficit += consumed - p->buffered;
        if (!p->empty)
            ++p->interruptions;
        p->empty = true;
        p->buffered = 0;
    } else {
        p->buffered -= consumed;
    }
    if (completedBytes) {
        p->lateReads += p->empty;
        p->empty = false;
        p->buffered += completedBytes;
    }
    p->lastUs = now;
}

unsigned playbackWaitUs(const Playback *playback, unsigned requested)
{
    uint64_t total = playback->buffered + requested;
    if (total <= PLAYBACK_CACHE_BYTES)
        return 0;
    return (unsigned) ((total - PLAYBACK_CACHE_BYTES + PLAYBACK_BYTES_PER_US - 1)
                       / PLAYBACK_BYTES_PER_US);
}
