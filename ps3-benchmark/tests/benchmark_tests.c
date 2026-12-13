#include "benchmark.h"

#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>

#define MIB (UINT64_C(1) << 20)

static void readPlanWrapsAcrossDiscFiles(void)
{
    ReadPlan plan;
    benchPlanInit(&plan, MODE_SEQUENTIAL, DISC_FILE_BYTES - MIB);
    ReadRequest request = benchPlanNext(&plan, 0);
    assert(request.file == 0 && request.offset == DISC_FILE_BYTES - MIB && request.bytes == MIB);
    request = benchPlanNext(&plan, 0);
    assert(request.file == 1 && request.offset == 0 && request.bytes == MIB);
    benchPlanInit(&plan, MODE_SEQUENTIAL, DISC_FILES * DISC_FILE_BYTES - MIB);
    request = benchPlanNext(&plan, 0);
    assert(request.file == DISC_FILES - 1 && request.offset == DISC_FILE_BYTES - MIB);
    request = benchPlanNext(&plan, 0);
    assert(request.file == 0 && request.offset == 0);

    benchPlanInit(&plan, MODE_BLOCKS, DISC_FILE_BYTES - 4096);
    request = benchPlanNext(&plan, BLOCK_COUNT - 1);
    assert(request.file == 0 && request.offset == DISC_FILE_BYTES - 4096 && request.bytes == 4096);
    for (unsigned i = 0; i < BLOCK_COUNT; ++i)
        assert(benchPlanNext(&plan, i).bytes == blockSizes[i]);
}

static void randomVisitsEveryAlignedBlockExactlyOnce(void)
{
    const unsigned slotBytes = 64u << 10;
    uint64_t slots = (DISC_FILES * DISC_FILE_BYTES - RANDOM_WARMUP_BYTES) / slotBytes;
    unsigned char *seen = calloc(slots, 1);
    assert(seen != NULL);
    ReadPlan first, second;
    benchPlanInit(&first, MODE_RANDOM, 0);
    benchPlanInit(&second, MODE_RANDOM, 2 * DISC_FILE_BYTES);
    for (uint64_t i = 0; i < slots + 1; ++i) {
        ReadRequest a = benchPlanNext(&first, 0);
        ReadRequest b = benchPlanNext(&second, 0);
        assert(a.file == b.file && a.offset == b.offset && a.bytes == b.bytes);
        assert(a.file < DISC_FILES && a.offset % slotBytes == 0 && a.offset + a.bytes <= DISC_FILE_BYTES);
        uint64_t block = (a.file * DISC_FILE_BYTES + a.offset) / slotBytes;
        assert(seen[block] == (i == slots));
        seen[block] = 1;
    }
    free(seen);
}

static void mixedUsesDisjointRegions(void)
{
    ReadPlan plan;
    benchPlanInit(&plan, MODE_MIXED, 0);
    for (unsigned i = 0; i < 80; ++i) {
        ReadRequest request = benchPlanNext(&plan, 0);
        assert((request.file >= DISC_FILES / 2) == (i % 8 == 7));
        assert(request.bytes == 256u << 10);
        assert(request.offset % request.bytes == 0);
    }
}

static void samplesCountActualBytesAndStalls(void)
{
    BenchStats stats = {0};
    benchStatsRecord(&stats, 12000000, 92, 100, 0, 16000000, -1);
    benchStatsAdvance(&stats, 3 * SECOND_US + 500000, false);
    benchStatsRecord(&stats, 7000000, 110, 200, 1, 8000000, 0);
    benchStatsAdvance(&stats, 4 * SECOND_US, true);
    BenchReport r = stats.report;
    assert(r.bytes == 19000000 && r.operations == 2 && r.errors == 1 && r.lastError == -1);
    assert(r.blockBytes[0] == 12000000 && r.blockBytes[1] == 7000000);
    assert(r.latencySumUs == 202 && r.latencyMaxUs == 110);
    assert(r.minMbps == 0 && r.maxMbps == 96 && r.currentMbps == 56);
    assert(r.belowUs == 3 * SECOND_US && r.historyCount == 4);
    assert(r.history[0] == 96 && r.history[1] == 0 && r.history[2] == 0 && r.history[3] == 56);
    assert(benchAverageMbps(&r) == 38);

    // A subsequent run starts with new counters and an empty graph.
    stats = (BenchStats) {0};
    benchStatsRecord(&stats, 1000000, 140, 500000, 0, 1000000, 0);
    benchStatsAdvance(&stats, 500000, true);
    assert(stats.report.historyCount == 1 && stats.report.errors == 0);
    assert(benchAverageMbps(&stats.report) == 16);

    stats = (BenchStats) {0};
    benchStatsRecord(&stats, 9000000, 100, SECOND_US, 0, 9000000, 0);
    benchStatsAdvance(&stats, SECOND_US + 1000, true);
    assert(stats.report.historyCount == 1 && stats.report.currentMbps == REFERENCE_MBPS);
    assert(stats.report.minMbps == REFERENCE_MBPS && stats.report.belowUs == 1000);
}

static void samplesKeepRecentWindowsAndLongCounters(void)
{
    BenchStats stats = {0};
    for (unsigned i = 1; i <= HISTORY_SIZE + 4; ++i) {
        benchStatsRecord(&stats, 60000000 + 1000000 * i, 100, SECOND_US, 0, 200000000, 0);
        benchStatsAdvance(&stats, SECOND_US * i, false);
    }
    assert(stats.report.bytes > UINT32_MAX);
    assert(stats.report.historyCount == HISTORY_SIZE && stats.report.historyBegin == 4);
    assert(stats.report.history[stats.report.historyBegin] == 520);
    assert(stats.report.history[(stats.report.historyBegin + HISTORY_SIZE - 1) % HISTORY_SIZE] == 1232);
    assert(stats.report.belowUs == 0);
}

static void latencyPercentilesUseRankAndBound(void)
{
    BenchStats stats = {0};
    for (unsigned i = 1; i <= 100; ++i)
        benchStatsRecord(&stats, 0, i, 0, 0, 4096, 0);
    benchStatsPercentiles(&stats);
    assert(stats.report.latencyP95Us == 95);
    assert(stats.report.latencyP99Us == 99);
    assert(stats.report.latencyMaxUs == 100);
    assert(stats.report.latencySumUs == 5050);

    stats = (BenchStats) {0};
    benchStatsRecord(&stats, 0, UINT64_C(5) << 32, 0, 0, 4096, 0);
    benchStatsPercentiles(&stats);
    assert(stats.report.latencyP95Us == UINT64_C(5) << 32);
}

static void playbackCountsDeficitOncePerInterruption(void)
{
    Playback p = { .buffered = 900000, .lastUs = 200 };
    playbackAdvance(&p, 50200, 0);
    assert(p.buffered == 450000 && p.interruptions == 0);
    playbackAdvance(&p, 150200, 0);
    assert(p.buffered == 0 && p.deficit == 450000 && p.underrunUs == 50000 && p.interruptions == 1);
    playbackAdvance(&p, 160200, 360000);
    assert(p.buffered == 360000 && p.deficit == 540000 && p.underrunUs == 60000);
    assert(p.lateReads == 1 && p.interruptions == 1);
    p.buffered = 2 * MIB;
    assert(playbackWaitUs(&p, 256 * 1024) == 29128);
}

int main(void)
{
    readPlanWrapsAcrossDiscFiles();
    randomVisitsEveryAlignedBlockExactlyOnce();
    mixedUsesDisjointRegions();
    samplesCountActualBytesAndStalls();
    samplesKeepRecentWindowsAndLongCounters();
    latencyPercentilesUseRankAndBound();
    playbackCountsDeficitOncePerInterruption();
    puts("PS3 benchmark core tests passed");
    return 0;
}
