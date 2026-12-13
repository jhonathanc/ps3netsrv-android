#ifndef BENCHMARK_H
#define BENCHMARK_H

#include <stdbool.h>
#include <stdint.h>

#define DISC_FILES 8
#define DISC_FILE_BYTES (UINT64_C(3) << 30)
#define RANDOM_WARMUP_BYTES (UINT64_C(1) << 30)
#define MAX_BLOCK_BYTES (4u << 20)
#define HISTORY_SIZE 90
#define BLOCK_COUNT 6
#define LATENCY_BUCKETS 512
#define REFERENCE_MBPS 72.0
#define WARMUP_US UINT64_C(3000000)
#define SECOND_US UINT64_C(1000000)

typedef enum {
    MODE_SEQUENTIAL, MODE_RANDOM, MODE_MIXED, MODE_BLOCKS,
    MODE_LATENCY, MODE_BLURAY, MODE_STABILITY, MODE_COUNT
} BenchMode;

typedef enum {
    BENCH_IDLE, BENCH_OPENING, BENCH_WARMUP, BENCH_RUNNING, BENCH_COMPLETE,
    BENCH_STOPPED, BENCH_ERROR
} BenchState;

typedef struct {
    unsigned file;
    uint64_t offset;
    unsigned bytes, phase;
} ReadRequest;

typedef struct {
    BenchMode mode;
    uint64_t nextSequential, randomIndex, mixedIndex;
} ReadPlan;

typedef struct {
    uint64_t elapsedUs, bytes, operations, errors, warmupErrors;
    uint64_t latencySumUs, latencyMaxUs, latencyP95Us, latencyP99Us, belowUs;
    uint64_t blockBytes[BLOCK_COUNT], blockUs[BLOCK_COUNT];
    uint64_t underrunUs, deficitBytes, interruptions, lateReads, bufferedBytes;
    double currentMbps, maxMbps, minMbps;
    float history[HISTORY_SIZE];
    unsigned historyBegin, historyCount;
    unsigned requestedBytes, phase;
    int32_t lastError;
    BenchState state;
} BenchReport;

typedef struct {
    BenchReport report;
    uint64_t bucketElapsedUs, bucketBytes, samples;
    uint64_t latencyHistogram[LATENCY_BUCKETS];
} BenchStats;

typedef struct {
    uint64_t buffered, lastUs, underrunUs, deficit, interruptions, lateReads;
    bool empty;
} Playback;

extern const unsigned blockSizes[BLOCK_COUNT];
extern const unsigned durations[];
extern const unsigned durationCount;

void benchPlanInit(ReadPlan *plan, BenchMode mode, uint64_t cursor);
ReadRequest benchPlanNext(ReadPlan *plan, unsigned phase);
void benchStatsAdvance(BenchStats *stats, uint64_t elapsedUs, bool finish);
void benchStatsRecord(BenchStats *stats, uint64_t bytes, uint64_t latencyUs, uint64_t phaseUs,
                      unsigned phase, unsigned requested, int32_t error);
void benchStatsPercentiles(BenchStats *stats);
double benchAverageMbps(const BenchReport *report);
void playbackAdvance(Playback *playback, uint64_t now, uint64_t completedBytes);
unsigned playbackWaitUs(const Playback *playback, unsigned requested);

#endif
