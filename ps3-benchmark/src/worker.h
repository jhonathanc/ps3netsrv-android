#ifndef BENCHMARK_WORKER_H
#define BENCHMARK_WORKER_H

#include "benchmark.h"

void workerInit(void);
uint64_t clockUs(void);
void workerStart(BenchMode mode, unsigned seconds);
void workerStop(void);
bool workerActive(void);
void workerJoin(void);
bool workerSnapshot(BenchReport *report, unsigned *revision);

#endif
